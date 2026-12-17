package main

// App feedback: stored in SQLite, then mailed to FEEDBACK_TO over SMTP (if configured).
// Storing first means nothing is lost when SMTP is down or not set up yet; unsent rows are
// retried by a background loop.

import (
	"crypto/tls"
	"database/sql"
	"encoding/json"
	"fmt"
	"log"
	"mime"
	"net"
	"net/http"
	"net/mail"
	"net/smtp"
	"strings"
	"sync"
	"time"
)

const feedbackSchema = `
CREATE TABLE IF NOT EXISTS app_feedback (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at INTEGER NOT NULL,
    message TEXT NOT NULL,
    reply_to TEXT,
    category TEXT,
    diagnostics TEXT,
    ip TEXT,
    sent_at INTEGER,
    send_error TEXT
);`

type Mailer struct {
	host, port, user, pass, from, to string
}

func (m Mailer) configured() bool { return m.host != "" && m.to != "" && m.from != "" }

func newMailer() Mailer {
	return Mailer{
		host: env("SMTP_HOST", ""), port: env("SMTP_PORT", "587"),
		user: env("SMTP_USER", ""), pass: env("SMTP_PASS", ""),
		from: env("FEEDBACK_FROM", env("SMTP_USER", "")),
		to:   env("FEEDBACK_TO", "hinna@evenbom.se"),
	}
}

func headerSafe(s string) string { return strings.NewReplacer("\r", " ", "\n", " ").Replace(s) }

// Send delivers one message. Port 465 = implicit TLS, anything else = STARTTLS (required).
func (m Mailer) Send(subject, body, replyTo string) error {
	var h strings.Builder
	fmt.Fprintf(&h, "From: Hinna feedback <%s>\r\n", m.from)
	fmt.Fprintf(&h, "To: %s\r\n", m.to)
	if replyTo != "" {
		fmt.Fprintf(&h, "Reply-To: %s\r\n", headerSafe(replyTo))
	}
	fmt.Fprintf(&h, "Subject: %s\r\n", mime.QEncoding.Encode("utf-8", headerSafe(subject)))
	fmt.Fprintf(&h, "Date: %s\r\n", time.Now().Format(time.RFC1123Z))
	h.WriteString("MIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n")
	msg := h.String() + strings.ReplaceAll(body, "\n", "\r\n")

	addr := net.JoinHostPort(m.host, m.port)
	var c *smtp.Client
	if m.port == "465" {
		conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 15 * time.Second}, "tcp", addr, &tls.Config{ServerName: m.host})
		if err != nil {
			return err
		}
		if c, err = smtp.NewClient(conn, m.host); err != nil {
			return err
		}
	} else {
		conn, err := net.DialTimeout("tcp", addr, 15*time.Second)
		if err != nil {
			return err
		}
		if c, err = smtp.NewClient(conn, m.host); err != nil {
			return err
		}
		if err := c.StartTLS(&tls.Config{ServerName: m.host}); err != nil {
			c.Close()
			return fmt.Errorf("STARTTLS: %w", err)
		}
	}
	defer c.Close()
	if m.user != "" {
		if err := c.Auth(smtp.PlainAuth("", m.user, m.pass, m.host)); err != nil {
			return fmt.Errorf("auth: %w", err)
		}
	}
	if err := c.Mail(m.from); err != nil {
		return err
	}
	if err := c.Rcpt(m.to); err != nil {
		return err
	}
	w, err := c.Data()
	if err != nil {
		return err
	}
	if _, err := w.Write([]byte(msg)); err != nil {
		return err
	}
	if err := w.Close(); err != nil {
		return err
	}
	return c.Quit()
}

type Feedback struct {
	db     *sql.DB
	mailer Mailer

	mu     sync.Mutex
	recent map[string][]time.Time // per-IP rate limit
	wake   chan struct{}
}

func NewFeedback(db *sql.DB) *Feedback {
	if _, err := db.Exec(feedbackSchema); err != nil {
		log.Printf("feedback schema: %v", err)
	}
	f := &Feedback{db: db, mailer: newMailer(), recent: map[string][]time.Time{}, wake: make(chan struct{}, 1)}
	if f.mailer.configured() {
		log.Printf("feedback: mailing to %s via %s", f.mailer.to, f.mailer.host)
	} else {
		log.Printf("feedback: SMTP not configured; messages are stored in SQLite only")
	}
	go f.sendLoop()
	return f
}

func clientIP(r *http.Request) string {
	if xf := r.Header.Get("X-Forwarded-For"); xf != "" {
		return strings.TrimSpace(strings.Split(xf, ",")[0])
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	return host
}

func (f *Feedback) allow(ip string) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	cut := time.Now().Add(-time.Hour)
	var keep []time.Time
	for _, t := range f.recent[ip] {
		if t.After(cut) {
			keep = append(keep, t)
		}
	}
	if len(keep) >= 5 { // 5 messages per hour per IP
		f.recent[ip] = keep
		return false
	}
	f.recent[ip] = append(keep, time.Now())
	return true
}

func (f *Feedback) Handle(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Message     string            `json:"message"`
		ReplyTo     string            `json:"reply_to"`
		Category    string            `json:"category"`
		Diagnostics map[string]string `json:"diagnostics"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32<<10)).Decode(&req); err != nil {
		writeErr(w, 400, "bad JSON")
		return
	}
	req.Message = strings.TrimSpace(req.Message)
	if len([]rune(req.Message)) < 3 {
		writeErr(w, 400, "Write a few words before sending")
		return
	}
	if len([]rune(req.Message)) > 5000 {
		writeErr(w, 400, "Keep feedback under 5000 characters")
		return
	}
	req.ReplyTo = strings.TrimSpace(req.ReplyTo)
	if req.ReplyTo != "" {
		a, err := mail.ParseAddress(req.ReplyTo)
		if err != nil {
			writeErr(w, 400, "That reply address doesn't look like an email address")
			return
		}
		req.ReplyTo = a.Address
	}
	ip := clientIP(r)
	if !f.allow(ip) {
		writeErr(w, 429, "Too many messages from this network. Try again in an hour.")
		return
	}
	diag, _ := json.Marshal(req.Diagnostics)
	_, err := f.db.Exec(`INSERT INTO app_feedback(created_at, message, reply_to, category, diagnostics, ip) VALUES (?,?,?,?,?,?)`,
		time.Now().Unix(), req.Message, req.ReplyTo, req.Category, string(diag), ip)
	if err != nil {
		writeErr(w, 500, "Couldn't save feedback")
		return
	}
	select {
	case f.wake <- struct{}{}:
	default:
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

// sendLoop mails stored, unsent feedback; it wakes on new messages and retries every 10 min.
func (f *Feedback) sendLoop() {
	for {
		if f.mailer.configured() {
			f.sendPending()
		}
		select {
		case <-f.wake:
		case <-time.After(10 * time.Minute):
		}
	}
}

func (f *Feedback) sendPending() {
	rows, err := f.db.Query(`SELECT id, created_at, message, COALESCE(reply_to,''), COALESCE(category,''), COALESCE(diagnostics,'')
	    FROM app_feedback WHERE sent_at IS NULL ORDER BY id LIMIT 20`)
	if err != nil {
		return
	}
	type item struct {
		id, at                       int64
		msg, reply, cat, diagnostics string
	}
	var items []item
	for rows.Next() {
		var it item
		rows.Scan(&it.id, &it.at, &it.msg, &it.reply, &it.cat, &it.diagnostics)
		items = append(items, it)
	}
	rows.Close()
	for _, it := range items {
		first := strings.SplitN(it.msg, "\n", 2)[0]
		if r := []rune(first); len(r) > 60 {
			first = string(r[:60]) + "…"
		}
		subject := "Hinna feedback: " + first
		if it.cat != "" {
			subject = "Hinna " + it.cat + ": " + first
		}
		var body strings.Builder
		body.WriteString(it.msg + "\n\n")
		if it.reply != "" {
			body.WriteString("Reply to: " + it.reply + "\n")
		} else {
			body.WriteString("No reply address given.\n")
		}
		body.WriteString("Received: " + time.Unix(it.at, 0).In(tzSE).Format("2006-01-02 15:04") + "\n")
		if it.diagnostics != "" && it.diagnostics != "null" {
			var d map[string]string
			if json.Unmarshal([]byte(it.diagnostics), &d) == nil && len(d) > 0 {
				body.WriteString("\nApp details\n")
				for k, v := range d {
					body.WriteString("  " + k + ": " + v + "\n")
				}
			}
		}
		if err := f.mailer.Send(subject, body.String(), it.reply); err != nil {
			log.Printf("feedback %d: send failed: %v", it.id, err)
			f.db.Exec(`UPDATE app_feedback SET send_error=? WHERE id=?`, err.Error(), it.id)
			return // SMTP problem: try again later
		}
		f.db.Exec(`UPDATE app_feedback SET sent_at=?, send_error=NULL WHERE id=?`, time.Now().Unix(), it.id)
		log.Printf("feedback %d mailed to %s", it.id, f.mailer.to)
	}
}

func (f *Feedback) AdminList(w http.ResponseWriter, r *http.Request) {
	rows, err := f.db.Query(`SELECT id, created_at, message, reply_to, category, diagnostics, sent_at, send_error
	    FROM app_feedback ORDER BY id DESC LIMIT 200`)
	if err != nil {
		writeErr(w, 500, err.Error())
		return
	}
	writeJSON(w, 200, map[string]any{"feedback": rowsToMaps(rows)})
}

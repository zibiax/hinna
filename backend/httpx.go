package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

var httpClient = &http.Client{Timeout: 20 * time.Second}

// UpstreamError is returned to the app as {"error": "..."} with Status.
type UpstreamError struct {
	Service, Detail string
	Status          int
}

func (e *UpstreamError) Error() string { return e.Service + ": " + e.Detail }

func upstream(service string, status int, format string, a ...any) *UpstreamError {
	return &UpstreamError{Service: service, Detail: fmt.Sprintf(format, a...), Status: status}
}

func doJSON(ctx context.Context, service string, req *http.Request, out any) error {
	return doJSONWith(httpClient, ctx, service, req, out)
}

func doJSONWith(client *http.Client, ctx context.Context, service string, req *http.Request, out any) error {
	countCall(service)
	req = req.WithContext(ctx)
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Accept", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return upstream(service, 502, "request failed: %v", err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 64<<20))
	if err != nil {
		return upstream(service, 502, "read failed: %v", err)
	}
	if resp.StatusCode != 200 {
		snippet := string(body)
		if len(snippet) > 200 {
			snippet = snippet[:200]
		}
		status := 502
		if resp.StatusCode == 404 {
			status = 404
		}
		return upstream(service, status, "HTTP %d: %s", resp.StatusCode, snippet)
	}
	if err := json.Unmarshal(body, out); err != nil {
		return upstream(service, 502, "bad JSON: %v", err)
	}
	return nil
}

func getJSON(ctx context.Context, service, base string, q url.Values, headers map[string]string, out any) error {
	u := base
	if len(q) > 0 {
		u += "?" + q.Encode()
	}
	req, _ := http.NewRequest("GET", u, nil)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	return doJSON(ctx, service, req, out)
}

func postJSON(ctx context.Context, service, u string, body any, headers map[string]string, out any) error {
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest("POST", u, bytes.NewReader(b))
	req.Header.Set("Content-Type", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	return doJSON(ctx, service, req, out)
}

// ttlCache is a small in-memory cache shared by all app users.
type ttlCache[V any] struct {
	mu  sync.Mutex
	ttl time.Duration
	max int
	m   map[string]ttlEntry[V]
}

type ttlEntry[V any] struct {
	exp time.Time
	v   V
}

func newTTLCache[V any](ttl time.Duration, max int) *ttlCache[V] {
	return &ttlCache[V]{ttl: ttl, max: max, m: map[string]ttlEntry[V]{}}
}

func (c *ttlCache[V]) Get(k string) (V, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.m[k]
	if !ok || time.Now().After(e.exp) {
		delete(c.m, k)
		var zero V
		return zero, false
	}
	return e.v, true
}

func (c *ttlCache[V]) Put(k string, v V) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.m) >= c.max {
		now := time.Now()
		for key, e := range c.m {
			if now.After(e.exp) {
				delete(c.m, key)
			}
		}
		for key := range c.m {
			if len(c.m) < c.max {
				break
			}
			delete(c.m, key)
		}
	}
	c.m[k] = ttlEntry[V]{time.Now().Add(c.ttl), v}
}

// flightGroup collapses concurrent identical upstream calls into one
// (100 users at the same station cost one Trafiklab request).
type flightGroup struct {
	mu sync.Mutex
	m  map[string]*flightCall
}

type flightCall struct {
	wg  sync.WaitGroup
	val any
	err error
}

func (g *flightGroup) Do(key string, fn func() (any, error)) (any, error) {
	g.mu.Lock()
	if g.m == nil {
		g.m = map[string]*flightCall{}
	}
	if c, ok := g.m[key]; ok {
		g.mu.Unlock()
		c.wg.Wait()
		return c.val, c.err
	}
	c := &flightCall{}
	c.wg.Add(1)
	g.m[key] = c
	g.mu.Unlock()
	c.val, c.err = fn()
	c.wg.Done()
	g.mu.Lock()
	delete(g.m, key)
	g.mu.Unlock()
	return c.val, c.err
}

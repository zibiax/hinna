# syntax=docker/dockerfile:1
FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/hinna-backend .

FROM alpine:3.22
RUN apk add --no-cache ca-certificates && adduser -D -u 10001 hinna && mkdir -p /data && chown hinna /data
COPY --from=build /out/hinna-backend /usr/local/bin/hinna-backend
COPY seed /srv/seed
ENV HINNA_DB=/data/hinna.sqlite HINNA_SEED_DIR=/srv/seed LISTEN=:8080
USER hinna
WORKDIR /srv
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s CMD wget -qO- http://127.0.0.1:8080/api/health >/dev/null || exit 1
ENTRYPOINT ["hinna-backend"]

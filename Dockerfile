# syntax=docker/dockerfile:1

# Stage 1: Build shared React management Web UI (embedded into Go binary)
FROM node:22-alpine AS web-builder
WORKDIR /src/web
RUN corepack enable
COPY web/package.json web/pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY web/ ./
RUN mkdir -p /src/server/internal/webui/dist && pnpm run build

# Stage 2: Build pure-Go headless server (CGO_ENABLED=0, multi-arch ready)
FROM --platform=$BUILDPLATFORM golang:1.26-alpine AS go-builder
ARG TARGETOS=linux
ARG TARGETARCH=amd64
WORKDIR /src/server
COPY server/go.mod server/go.sum ./
RUN go mod download
COPY server/ ./
COPY --from=web-builder /src/server/internal/webui/dist ./internal/webui/dist
RUN CGO_ENABLED=0 GOOS=${TARGETOS} GOARCH=${TARGETARCH} \
    go build -trimpath -ldflags="-s -w" -o /out/fy1otp-server ./cmd/fy1otp-server

# Stage 3: Minimal runtime image with CA certificates (IMAP TLS / OAuth2 HTTPS) and tzdata
FROM alpine:3.21
RUN apk add --no-cache ca-certificates tzdata \
    && addgroup -S fy1otp \
    && adduser -S -G fy1otp -H -s /sbin/nologin fy1otp \
    && mkdir -p /data \
    && chown fy1otp:fy1otp /data

COPY --from=go-builder /out/fy1otp-server /usr/local/bin/fy1otp-server

USER fy1otp
VOLUME ["/data"]
EXPOSE 18492/tcp 18493/udp

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -q --spider http://127.0.0.1:18492/api/v1/health || exit 1

ENTRYPOINT ["/usr/local/bin/fy1otp-server"]
CMD ["-lan", "-data-dir", "/data"]

FROM golang:1.24-alpine AS builder
WORKDIR /src
COPY go.mod main.go ./
RUN CGO_ENABLED=0 GOOS=linux go build -o /bonding-server .

FROM alpine:3.20
RUN apk add --no-cache ca-certificates
COPY --from=builder /bonding-server /usr/local/bin/bonding-server
EXPOSE 9443/tcp
ENV BONDING_LISTEN=:9443
ENV BONDING_AUTH_KEY=change-me-in-production
ENTRYPOINT ["/usr/local/bin/bonding-server"]

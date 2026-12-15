FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -o /terminal-gateway .

FROM alpine:3.23
RUN apk add --no-cache ca-certificates
COPY --from=build /terminal-gateway /terminal-gateway
USER 65532:65532
EXPOSE 8082
ENTRYPOINT ["/terminal-gateway"]

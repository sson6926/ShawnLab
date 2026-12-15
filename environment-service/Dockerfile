FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go schema.sql ./
RUN CGO_ENABLED=0 go build -trimpath -o /environment-service .

FROM alpine:3.23
RUN apk add --no-cache ca-certificates
COPY --from=build /environment-service /environment-service
USER 65532:65532
EXPOSE 8081
ENTRYPOINT ["/environment-service"]

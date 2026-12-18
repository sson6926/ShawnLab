FROM golang:1.25-alpine AS build
WORKDIR /src
COPY main.go main_test.go ./
RUN go test main.go main_test.go
RUN CGO_ENABLED=0 go build -trimpath -o /shawnlab-read-answer main.go

FROM busybox:1.37
COPY --from=build --chmod=0555 /shawnlab-read-answer /usr/local/bin/shawnlab-read-answer
WORKDIR /tmp
USER 65532:65532

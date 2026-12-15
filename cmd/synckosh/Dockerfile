FROM golang:1.26-alpine AS build
WORKDIR /src
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /synckosh .

FROM alpine:3
RUN apk add --no-cache ca-certificates && adduser -D -u 1000 synckosh && install -d -o synckosh /data
COPY --from=build /synckosh /usr/local/bin/synckosh
USER synckosh
ENV SYNCKOSH_DATA=/data
VOLUME /data
EXPOSE 8484
ENTRYPOINT ["synckosh"]
CMD ["serve", "--addr", "0.0.0.0:8484"]

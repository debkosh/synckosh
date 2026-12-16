# Run your own synckosh server

One program and one folder. It needs no other service.

```sh
go install github.com/debkosh/synckosh/cmd/synckosh@latest
synckosh user add asha
synckosh serve
```

Open http://127.0.0.1:8484, sign in, make a bucket, and paste its address into your app.

Or with Docker, from a checkout of this repo:

```sh
docker build -t synckosh cmd/synckosh
docker run -d --name synckosh -p 8484:8484 -v synckosh:/data -e SYNCKOSH_URL=https://sync.example.com synckosh
docker exec -it synckosh synckosh user add asha
```

## On a domain

Put a proxy that does HTTPS in front, and tell synckosh the address people use:

```sh
synckosh serve --url https://sync.example.com
```

With [Caddy](https://caddyserver.com) the whole proxy is:

```
sync.example.com {
	reverse_proxy 127.0.0.1:8484
}
```

Another proxy must pass `Host` and set `X-Forwarded-Proto`. Local sign-in is not rate limited; limit
`/auth/local` in the proxy if the server faces the internet.

## Users

`synckosh user add|passwd|disable|enable NAME` and `synckosh user list`. There is no sign-up page.

Someone who signs in a new way, such as Google after a password, gets the account that already has
their verified email or phone number. For an account with a password, say what its email is with
`synckosh user email NAME EMAIL`.

To let people sign in with an OpenID Connect provider (Google, Keycloak, Okta, Logto or any other), set
`OIDC_ISSUER_URL`, `OIDC_CLIENT_ID` and `OIDC_CLIENT_SECRET`, and register
`https://sync.example.com/auth/callback` there. Anyone that provider signs in gets an account, so
limit who it lets in. Local users still sign in at `/auth/local`.

## Data and backups

Everything is in `~/.synckosh` (`--data DIR` or `SYNCKOSH_DATA` to change it): `synckosh.db`, and
`session.key`, without which people only have to sign in again. `synckosh backup FILE` copies the
database while the server runs.

After restoring an old copy, devices may have newer items than the server. Use **Empty** on a bucket to
start it again from its devices.

# The public door: Caddy with the sign-in pages (web/) built in. Build context is the repository root.
FROM node:22-alpine AS build
WORKDIR /src
COPY site site
COPY web web
RUN node web/build.mjs

FROM caddy:2-alpine
# in the image and not mounted, so that 'ankita update' brings a changed one into force by itself
COPY deploy/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /src/web/dist /srv/web

# The public door: Caddy with the sign-in pages (web/) built in. Build context is the repository root.
FROM node:22-alpine AS build
WORKDIR /src
COPY site site
COPY web web
RUN node web/build.mjs

FROM caddy:2-alpine
COPY --from=build /src/web/dist /srv/web

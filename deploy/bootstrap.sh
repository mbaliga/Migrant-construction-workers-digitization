#!/usr/bin/env bash
# Turns a new Ubuntu 24.04 server (4 GB memory) into the ankita.support beta server. Safe to run again.
# Paste into the cloud provider's "launch script" box, or run as root (docs/BETA_DEPLOY.md has the exact line).
# Env: ANKITA_REF (branch or tag; default: the repository's default branch), API_DOMAIN (default api.ankita.support)
set -euo pipefail
main() {
  [ "$(id -u)" = 0 ] || { echo "run this as root (sudo bash)" >&2; exit 1; }
  local repo=https://github.com/mbaliga/Migrant-construction-workers-digitization.git src=/opt/ankita/src
  export DEBIAN_FRONTEND=noninteractive HOME="${HOME:-/root}"
  apt-get update -q
  apt-get install -yq docker.io docker-buildx docker-compose-v2 git openssl unattended-upgrades cron
  systemctl enable --now docker cron

  # headroom for the first build on a 4 GB machine
  if ! swapon --show | grep -q .; then
    fallocate -l 3G /swapfile
    chmod 600 /swapfile
    mkswap /swapfile > /dev/null
    swapon /swapfile
    grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  fi

  mkdir -p /opt/ankita
  chmod 700 /opt/ankita
  if [ -d "$src/.git" ]; then
    git -C "$src" pull --ff-only
  else
    git clone --depth 1 ${ANKITA_REF:+--branch "$ANKITA_REF"} "$repo" "$src"
  fi
  ln -sfn "$src/deploy/ankita" /usr/local/bin/ankita
  # nightly backup at 02:30 India time (the server clock is UTC); every ten minutes the ids of deleted records, kept outside the database
  printf 'PATH=/usr/local/bin:/usr/bin:/bin\n0 21 * * * root ankita backup >/var/log/ankita-backup.log 2>&1\n*/10 * * * * root ankita deleted >/dev/null 2>&1\n' > /etc/cron.d/ankita-backup
  ankita up
  echo "ankita beta server ready. Next: 'sudo ankita testers' and 'sudo ankita secrets'."
}
main "$@"

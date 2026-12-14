#!/bin/bash
# Starts Jenkins and its Linux agent with Docker Compose; run it again to update.
# The first run writes .env with a random admin password (user admin).
set -euo pipefail
cd "$(dirname "$0")"
umask 077
compose="docker compose"
[ -w /var/run/docker.sock ] || compose="sudo docker compose"

if [ ! -f .env ]; then
  echo "JENKINS_ADMIN_PASSWORD=$(openssl rand -hex 16)" > .env
  echo "Wrote .env with the admin password"
fi
set -a; . ./.env; set +a
port=${JENKINS_PORT:-8090}

$compose up -d --build jenkins
echo "Waiting for Jenkins"
for _ in $(seq 90); do
  curl -fsS -o /dev/null -u "admin:$JENKINS_ADMIN_PASSWORD" "http://127.0.0.1:$port/api/json" && break
  sleep 2
done

# The inbound agent's secret is known only once the controller has created the node.
secret=$(curl -fsS -u "admin:$JENKINS_ADMIN_PASSWORD" "http://127.0.0.1:$port/computer/linux-1/jenkins-agent.jnlp" |
  sed -n 's:.*<argument>\([0-9a-f]\{64\}\)</argument>.*:\1:p' | head -1)
[ -n "$secret" ] || { echo "Could not read the agent secret" >&2; exit 1; }
grep -v '^AGENT_SECRET=' .env > .env.tmp || true
echo "AGENT_SECRET=$secret" >> .env.tmp
mv .env.tmp .env

AGENT_SECRET=$secret $compose up -d --build agent
echo "Jenkins is on 127.0.0.1:$port (user admin, password in $(pwd)/.env)"

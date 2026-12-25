# The image a Claude Code deploy runs. Anthropic publishes none, so this one is built here:
#
#   ./mc build claude-code [version]      # → localhost/claude-code:<version>
#
# What libs/agent-framework-claude-code relies on, and nothing else: the user `node`, /data owned
# by it, `claude` and `claude-agent` on PATH, and node itself (the session reader is a node script).
# poppler-utils is Claude Code's own need: without `pdftoppm` it cannot read a PDF page by page.
FROM node:24-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates curl git openssh-client poppler-utils procps tini \
 && rm -rf /var/lib/apt/lists/*

ARG CLAUDE_CODE_VERSION=latest
RUN npm install -g @anthropic-ai/claude-code@${CLAUDE_CODE_VERSION} && npm cache clean --force

COPY claude-agent /usr/local/bin/claude-agent

# A fresh named volume mounted on /data inherits this tree and its ownership.
RUN chmod 755 /usr/local/bin/claude-agent \
 && mkdir -p /data/profiles/default /data/workspace \
 && chown -R node:node /data

# DISABLE_UPDATES: the image tag is the version. Moving to another is a redeploy, not a self-update.
ENV CLAUDE_CONFIG_DIR=/data/profiles/default \
    DISABLE_UPDATES=1 \
    LANG=C.UTF-8

USER node
WORKDIR /data/workspace

# tini reaps what `docker exec` leaves behind and passes SIGTERM on; `sleep` as PID 1 ignores it.
ENTRYPOINT ["tini", "--"]
CMD ["sleep", "infinity"]

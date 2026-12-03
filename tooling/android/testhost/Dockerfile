# A test host for the emulator (plan §5.1): sshd on port 2222 and tmux, user `tmls`, logging in
# only with the public key given as AUTHORIZED_KEY. The emulator reaches it at 10.0.2.2:2222.
#   docker build -t tmls-testhost tooling/android/testhost
#   docker run -d -p 2222:2222 -e AUTHORIZED_KEY="$(cat key.pub)" tmls-testhost
FROM debian:trixie-slim
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends openssh-server tmux procps locales python3 \
 && rm -rf /var/lib/apt/lists/* \
 && useradd -m -s /bin/bash tmls \
 && mkdir -p /run/sshd \
 && printf 'Port 2222\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nPermitRootLogin no\nAcceptEnv LANG LC_*\n' > /etc/ssh/sshd_config.d/tmls.conf
COPY entrypoint.sh /entrypoint.sh
# KB-8's test: a stand-in for Claude Code's input bar (bracketed paste, Enter submits)
COPY --chmod=755 paste-stub /usr/local/bin/paste-stub
EXPOSE 2222
ENTRYPOINT ["/bin/sh", "/entrypoint.sh"]

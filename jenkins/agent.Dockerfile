# Linux agent for the version and RunPod stages (labels unity-ci, linux): git, python3, uv.
# The Unity builds themselves run on RunPod, so the agent only waits for them.
FROM jenkins/inbound-agent:latest-jdk21

USER root
RUN apt-get update \
 && apt-get install -y --no-install-recommends git python3 curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*

USER jenkins
RUN curl -LsSf https://astral.sh/uv/install.sh | env UV_NO_MODIFY_PATH=1 sh
ENV PATH=/home/jenkins/.local/bin:$PATH

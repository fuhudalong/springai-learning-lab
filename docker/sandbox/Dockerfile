# harness-sandbox:dev — 轻量级 Agent 沙盒基础镜像（~220MB）
# 构建命令（在 springai-learning-lab 根目录执行）：
#   docker build -t harness-sandbox:dev -f docker/sandbox/Dockerfile .
# 如暂不想构建，可直接使用默认配置 harness.sandbox.docker.image=python:3.12-slim（零构建自动拉取）

FROM python:3.12-slim

ARG APT_MIRROR=mirrors.tuna.tsinghua.edu.cn
ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_INDEX_URL=${PIP_INDEX_URL} \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

# 切国内清华源加速构建，装常用 CLI 工具（bash / git / curl / jq / ripgrep）
RUN if [ -f /etc/apt/sources.list.d/debian.sources ]; then \
        sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list.d/debian.sources; \
    fi && \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        bash \
        ca-certificates \
        curl \
        git \
        jq \
        ripgrep \
        unzip && \
    rm -rf /var/lib/apt/lists/*

# 预装常用数据分析与脚本基础库（轻量快速，后续可按需扩展）
RUN pip install --no-cache-dir \
        httpx \
        pandas \
        openpyxl \
        pyyaml

WORKDIR /workspace

CMD ["sh", "-c", "sleep infinity"]

FROM mcr.microsoft.com/devcontainers/base:ubuntu-24.04

RUN apt-get update \
    && apt-get install -y --no-install-recommends openjdk-25-jdk-headless maven \
    && rm -rf /var/lib/apt/lists/* \
    && ln -s /usr/lib/jvm/java-25-openjdk-* /usr/lib/jvm/java-25

ENV JAVA_HOME=/usr/lib/jvm/java-25
ENV PATH="${JAVA_HOME}/bin:${PATH}"
ENV MAVEN_OPTS="--sun-misc-unsafe-memory-access=allow"

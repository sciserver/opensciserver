FROM python:3.12-slim
ARG SOURCE_REPOSITORY
LABEL org.opencontainers.image.source=$SOURCE_REPOSITORY
RUN mkdir -p /home/idies /opt && chown 1000:1000 /home/idies
COPY startup.sh /opt/startup.sh
COPY probe.py /opt/probe.py
RUN chmod 755 /opt/startup.sh
USER 1000:1000
WORKDIR /home/idies
ENTRYPOINT ["/bin/bash"]

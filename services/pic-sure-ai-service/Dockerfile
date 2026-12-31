FROM amazoncorretto:25-alpine@sha256:027310590da693629c2cf704d2f87e9359c33ee2f02bcaa777680b2f4b94f4c7
WORKDIR /app
# The workbench starts its sandboxes through the container runtime's socket; RuntimeCommands runs this client (DOCKER_HOST names the socket).
# Pinned to the major version only: Alpine deletes a package's old version when it publishes a new one, and an exact pin would then fail the build.
RUN apk add --no-cache 'docker-cli=~29'
COPY target/pic-sure-ai-service-*.jar /app/app.jar
ENV PICSURE_ACTUATOR_EXPOSURE=health
# Heap dumps are off by default; this says so outright, because a dump would hold cohort rows the workbench streams through memory. A JAVA_TOOL_OPTIONS set at deploy would replace it, so deploy-ai-service.sh passes the same flag in JAVA_OPTS.
ENV JAVA_TOOL_OPTIONS=-XX:-HeapDumpOnOutOfMemoryError
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD wget -q --spider http://127.0.0.1:${SERVER_PORT:-8080}/ai/actuator/health/liveness || exit 1

# run unprivileged: the image only reads the root-owned jar, so a bare numeric non-root UID suffices (satisfies runAsNonRoot)
USER 1000:1000
ENTRYPOINT ["sh", "-c", "java ${JAVA_OPTS} -jar /app/app.jar"]

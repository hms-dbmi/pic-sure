# Digest-pinned Corretto 25 Alpine runtime image.
FROM amazoncorretto:25-alpine@sha256:027310590da693629c2cf704d2f87e9359c33ee2f02bcaa777680b2f4b94f4c7
WORKDIR /app
# spring-boot-maven-plugin:repackage also emits *.jar.original, which this glob excludes.
COPY target/pic-sure-secret-scanning-*.jar app.jar
USER 10001:10001
# The gateway reaches this service at http://pic-sure-secret-scanning:8080.
EXPOSE 8080
# No HEALTHCHECK: the base image has no wget/curl. Health is polled externally via GET /health.
# exec makes java PID 1 in every shell, so SIGTERM reaches the JVM and Spring's
# graceful shutdown (server.shutdown: graceful) actually runs.
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /app/app.jar"]

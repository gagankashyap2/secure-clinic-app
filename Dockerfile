FROM eclipse-temurin:21.0.13.1_2-jdk-alpine AS build

WORKDIR /workspace
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/ src/
RUN chmod +x mvnw && ./mvnw -B package -DskipTests

FROM eclipse-temurin:21.0.13.1_2-jre-jammy AS runtime

WORKDIR /app
# CVE-2026-136270 is fixed in these three packages (2.35-0ubuntu3.19), but the newest base image still has
# .18. Remove this step once a newer eclipse-temurin tag carries the fix.
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade libc6 libc-bin locales \
    && rm -rf /var/lib/apt/lists/*
RUN groupadd --system app && useradd --system --gid app --no-create-home app
COPY --from=build --chown=app:app /workspace/target/secure-clinic-app-*.jar /app/app.jar
# The audit head lives here. A new volume mounted on it takes over this owner.
RUN mkdir -p /var/lib/clinic/audit && chown app:app /var/lib/clinic/audit && chmod 700 /var/lib/clinic/audit
ENV CLINIC_AUDIT_HEAD_FILE=/var/lib/clinic/audit/head

USER app:app
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --retries=3 CMD bash -ec 'exec 3<>/dev/tcp/127.0.0.1/8080; printf "GET /healthz HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3; IFS= read -r status <&3; [[ "$status" == *" 200 "* ]]'
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

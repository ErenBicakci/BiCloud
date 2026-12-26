# Not Alpine: docker-java's unix socket layer (junixsocket) cannot load on musl and
# connecting to /var/run/docker.sock fails with "Connection refused".
FROM eclipse-temurin:21-jre

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY target/bicloud-gateway-*.jar app.jar

EXPOSE 9000

ENV SPRING_APPLICATION_NAME=bicloud-gateway

ENTRYPOINT ["java", "-jar", "app.jar"]

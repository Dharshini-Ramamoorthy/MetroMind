# Multi-stage Dockerfile for Maintenance Service
# Stage 1: Build JAR
FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /build

COPY pom.xml .
RUN mvn dependency:go-offline -B

COPY src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Runtime
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

RUN apk add --no-cache su-exec \
    && addgroup -S kmrl \
    && adduser -S kmrl -G kmrl \
    && mkdir -p /app/cof-uploads \
    && chown -R kmrl:kmrl /app/cof-uploads

COPY --from=builder /build/target/*.jar app.jar
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
RUN chmod 755 /usr/local/bin/docker-entrypoint.sh

EXPOSE 8084

ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]

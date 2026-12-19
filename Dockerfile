# syntax=docker/dockerfile:1
# TradeEngine exchange service. SIMULATION ONLY: synthetic instruments and accounts, no connection
# to any broker, exchange or market data feed.
#
#   docker build -t tradeengine .
#   docker run --rm -p 127.0.0.1:8074:8074 -e TRADEENGINE_ADMIN_TOKEN=change-me-local-only tradeengine

# 1. Browser terminal (React + Vite) -> exchange-service static resources
FROM node:22-alpine AS web
WORKDIR /src/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN mkdir -p ../exchange-service/src/main/resources && npm run build

# 2. Java modules
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY engine-core/pom.xml engine-core/
COPY exchange-service/pom.xml exchange-service/
COPY walkthrough/pom.xml walkthrough/
RUN ./mvnw -B -q dependency:go-offline -DskipTests || true
COPY engine-core/ engine-core/
COPY exchange-service/ exchange-service/
COPY walkthrough/ walkthrough/
COPY --from=web /src/exchange-service/src/main/resources/static/ exchange-service/src/main/resources/static/
RUN ./mvnw -B -q package -DskipTests

# 3. Runtime: JRE only, non-root, read-only friendly (all writes go to /data)
FROM eclipse-temurin:21-jre
RUN groupadd --system --gid 10001 tradeengine \
 && useradd --system --uid 10001 --gid tradeengine --home-dir /app --shell /usr/sbin/nologin tradeengine \
 && mkdir -p /app /data && chown tradeengine:tradeengine /data
WORKDIR /app
COPY --from=build /src/exchange-service/target/tradeengine-exchange.jar /app/tradeengine-exchange.jar
COPY --from=build /src/engine-core/target/tradeengine-core.jar /app/tradeengine-core.jar
COPY samples/ /app/samples/
USER tradeengine
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
VOLUME ["/data"]
EXPOSE 8074
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
  CMD ["java", "-cp", "/app/tradeengine-core.jar", "io.ariovistas.tradeengine.cli.HealthProbe", "http://127.0.0.1:8074/actuator/health"]
ENTRYPOINT ["java", "-jar", "/app/tradeengine-exchange.jar", "--server.address=0.0.0.0", "--tradeengine.data-dir=/data"]

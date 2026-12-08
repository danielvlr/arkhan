# ---- deps: Maven + JDK, with the project's dependencies downloaded.
# Only pom.xml is copied first, so this layer is rebuilt when dependencies change, not on
# every source edit.
FROM maven:3.9-eclipse-temurin-17 AS deps
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

# ---- test: `docker build --target test backend` runs the whole test suite inside a container.
FROM deps AS test
COPY src ./src
RUN mvn -B test

# ---- build: the executable jar. Tests are a separate target so that building the image does
# not depend on them passing twice.
FROM deps AS build
COPY src ./src
RUN mvn -B -q package -DskipTests

# ---- runtime: a JRE and the jar, nothing else.
# Debian/Ubuntu base (glibc) on purpose: DuckDB ships a native library, and the JDBC jar's
# Linux builds are linked against glibc, not Alpine's musl.
FROM eclipse-temurin:17-jre-jammy AS runtime
RUN useradd --system --uid 10001 --create-home --home-dir /app app \
    && mkdir -p /data && chown app:app /data
WORKDIR /app
COPY --from=build /build/target/outage-explorer-*.jar /app/app.jar
COPY --chmod=755 docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

# Data (raw Parquet, model, run log) lives outside the image, on a volume.
ENV OUTAGE_DATA_DIR=/data \
    JAVA_OPTS="-XX:MaxRAMPercentage=50"
VOLUME /data
USER app
EXPOSE 8080
ENTRYPOINT ["docker-entrypoint.sh"]
CMD ["serve"]

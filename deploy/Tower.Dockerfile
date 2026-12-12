FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY backend ./backend
COPY index.html app.js alerts.js finance.js integration-standard.js styles.css ./
COPY docs/project-control-protocol.md ./docs/
RUN --mount=type=cache,target=/root/.m2 mvn -B -f backend/pom.xml -Prelease verify

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/backend/target/poolguard-control-plane-*.jar /app/tower.jar
RUN useradd -m -u 10001 tower && chown tower:tower /app
USER tower
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/tower.jar"]

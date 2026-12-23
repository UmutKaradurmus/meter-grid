# The web UI, then the jar with the UI inside it, then a small layered runtime image. The simulator is the same image
# started with the sim profile.
FROM node:24-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY src/main src/main
COPY --from=web /web/dist src/main/resources/static
# The Maven repository lives in a build cache, so a code change does not download the world again.
RUN --mount=type=cache,target=/root/.m2 sh mvnw -B -ntp -q package -Dmaven.test.skip=true \
    && java -Djarmode=tools -jar target/meter-grid-*.jar extract --layers --destination layers \
         --application-filename app.jar

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /app/layers/dependencies/ ./
COPY --from=build /app/layers/spring-boot-loader/ ./
COPY --from=build /app/layers/snapshot-dependencies/ ./
COPY --from=build /app/layers/application/ ./
USER app
EXPOSE 8405
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

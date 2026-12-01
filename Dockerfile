# syntax=docker/dockerfile:1

FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -DskipTests -pl ledgerline-app -am package \
 && cp ledgerline-app/target/ledgerline-app-*-exec.jar /ledgerline.jar

FROM eclipse-temurin:21.0.13.1_2-jre-noble
RUN useradd --system --no-create-home --shell /usr/sbin/nologin ledgerline
WORKDIR /app
COPY --from=build /ledgerline.jar /app/ledgerline.jar
USER ledgerline
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/ledgerline.jar"]

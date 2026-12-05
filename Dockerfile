FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/schedule-bot-1.0.0.jar app.jar
VOLUME /data
EXPOSE 8080
CMD java -jar app.jar

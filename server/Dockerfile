FROM eclipse-temurin:17-jdk AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
RUN sh mvnw -B -ntp -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/driveflow.jar app.jar
RUN mkdir -p /app/data/files && chown -R 10001:0 /app/data
USER 10001
ENTRYPOINT ["java", "-jar", "app.jar"]

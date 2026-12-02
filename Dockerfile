# Build with the Java 17 toolchain and the project's Maven wrapper.
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B dependency:go-offline

COPY src/ src/
RUN ./mvnw -B package -DskipTests

# Run the packaged Spring Boot application on a small Java 17 runtime image.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /workspace/target/upi-offline-mesh-0.0.1-SNAPSHOT.jar app.jar

ENV SPRING_PROFILES_ACTIVE=deployment
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

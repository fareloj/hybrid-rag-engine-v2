FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /app

COPY pom.xml ./
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre-alpine

RUN apk add --no-cache curl
WORKDIR /app

COPY --from=builder /app/target/gateway-java-0.1.0.jar /app/app.jar

ENV PORT=8080
ENV GATEWAY_DB_URL=jdbc:h2:file:/data/gateway;AUTO_SERVER=TRUE
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]

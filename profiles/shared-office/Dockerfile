FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
RUN apt-get update && apt-get install -y --no-install-recommends python3 git && rm -rf /var/lib/apt/lists/*
COPY pom.xml ./
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp dependency:go-offline
COPY src/main ./src/main
COPY profiles/shared-office/build.py profiles/shared-office/native.patch ./profiles/shared-office/
COPY profiles/shared-office/src ./profiles/shared-office/src
RUN --mount=type=cache,target=/root/.m2 python3 profiles/shared-office/build.py --output /build/crm.jar

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY --from=build /build/crm.jar app.jar
RUN mkdir -p /app/uploads
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

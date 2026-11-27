FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,id=pos-api-gradle,target=/root/.gradle ./gradlew bootJar --no-daemon -q

FROM eclipse-temurin:17-jre
COPY --from=build /src/build/libs/app.jar /app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app.jar"]

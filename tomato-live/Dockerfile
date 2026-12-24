# Build with a plain JDK: the project has zero third-party dependencies.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src ./src
RUN mkdir out && javac -d out $(find src/main -name '*.java')

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
RUN mkdir -p /app/data && chown 10001:10001 /app/data
ENV PORT=8080
EXPOSE 8080
USER 10001
CMD ["java", "-XX:MaxRAMPercentage=75", "-cp", "out", "com.tomato.Main"]

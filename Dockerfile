# Compile the standalone Java HTTP server in a temporary build stage.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /app
COPY HrAttendanceServer.java ./
RUN javac -encoding UTF-8 -d build HrAttendanceServer.java

# Ship only the compiled server and static app assets in the runtime image.
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/build ./build
COPY static ./static
ENV HR_HOST=0.0.0.0
ENV HR_DATA_FILE=/var/data/attendance.properties
ENV HR_COOKIE_SECURE=true
ENV HR_REQUIRE_BOOTSTRAP_KEY=true
EXPOSE 10000
CMD ["java", "-cp", "/app/build", "HrAttendanceServer"]

FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /src
RUN jlink --add-modules java.se,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,jdk.naming.dns,jdk.charsets --strip-debug --no-man-pages --no-header-files --output /opt/supplier-jre
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=/app/libs
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp test

FROM mysql:8.4.6
COPY --from=build /opt/supplier-jre /opt/java
COPY --from=build /app/libs /app/libs
COPY --from=build /src/target/classes /app/classes
COPY --from=build /src/target/classes/fixtures/*.pdf /app/samples/
COPY sql/ /app/sql/
COPY --chmod=0755 start.sh health.sh /app/
COPY --chmod=0755 export-bindings.sh /app/export-bindings
RUN useradd --system --home-dir /nonexistent --shell /sbin/nologin supplier
ENV PATH=/opt/java/bin:$PATH
EXPOSE 28084 22084 3306
HEALTHCHECK --interval=30s --timeout=12s --start-period=90s --retries=3 CMD ["/app/health.sh"]
ENTRYPOINT ["/app/start.sh"]

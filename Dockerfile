# Mini DB Engine - optional HTTP backend (the real Java engine) in a container.
# The frontend can drive it in "Java engine" mode for real files and real kill -9.
#
#   docker build -t mini-db-engine .
#   docker run --rm -p 8080:8080 -v minidb-data:/data mini-db-engine
#   -> http://localhost:8080/api/status

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY java-engine/src ./src
RUN mkdir -p /out && javac -d /out $(find src/main/java -name '*.java')

FROM eclipse-temurin:21-jre
LABEL org.opencontainers.image.title="mini-db-engine" \
      org.opencontainers.image.description="Crash-resistant page storage engine: WAL, CRC32, copy-on-write, crash recovery" \
      org.opencontainers.image.authors="Jatin Prakash <jatinprakash814@gmail.com>" \
      org.opencontainers.image.licenses="MIT"
WORKDIR /app
COPY --from=build /out /app
COPY java-engine/results /app/results
RUN useradd --system --uid 10001 minidb && mkdir -p /data && chown -R minidb /data /app
USER minidb
ENV MINIDB_HOST=0.0.0.0 \
    PORT=8080
EXPOSE 8080
VOLUME ["/data"]
CMD ["sh", "-c", "exec java -cp /app com.jatinprakash.minidb.web.ApiServer ${PORT} /data"]

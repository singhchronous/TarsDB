# One TarsDB node (design 11.8). Build the jar first (mvn package), then:
#   docker compose -f deploy/compose.yaml up -d --build
FROM eclipse-temurin:25-jre
COPY tars-server/target/tars.jar /opt/tars/tars.jar
VOLUME /var/lib/tars
EXPOSE 7001 7101 7201
# docker stop sends SIGTERM: the node's polite stop (design 11.5). docker kill -s KILL is the crash.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/opt/tars/tars.jar"]
CMD ["server", "--config", "/etc/tars/node.conf"]

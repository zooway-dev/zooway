FROM eclipse-temurin:21-jre
WORKDIR /opt/zooway
COPY gateway-*.jar gateway.jar
USER 10001:10001
ENTRYPOINT ["java","-jar","gateway.jar"]

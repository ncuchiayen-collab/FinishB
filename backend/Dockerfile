# 先在主機執行 mvn clean package，再建映像。
# 暫用本機已有的 maven 映像作執行環境；正式部署前換成 eclipse-temurin:21-jre。
FROM maven:3.9-eclipse-temurin-21
WORKDIR /app
COPY target/app.jar app.jar
RUN useradd -r tcm
USER tcm
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

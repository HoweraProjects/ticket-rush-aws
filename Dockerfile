# 應用映像（規格書第 11 節）：只包含已建好的 jar。
# 建置前先在本機執行 ./mvnw -DskipTests package；infra/scripts/build-push.sh 會自動做這兩步。
# EC2 是 x86（t3.small），在其他架構的電腦上建置時加 --platform linux/amd64。
FROM eclipse-temurin:21-jre

RUN groupadd --system app && useradd --system --gid app --no-create-home app
WORKDIR /app
COPY target/ticket-demo-*.jar /app/app.jar
USER app

EXPOSE 8080
# 依容器可用記憶體設定 heap；t3.small（2 GiB）約可用 1.4 GiB
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]

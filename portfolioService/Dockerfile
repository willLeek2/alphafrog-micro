FROM eclipse-temurin:17-jdk-noble

# portfolioService 的版本继承父 POM（1.0.0-SNAPSHOT），Jar 名一般为 portfolioService-1.0.0-SNAPSHOT.jar
COPY target/portfolioService-1.0.0-SNAPSHOT.jar /app.jar

ENTRYPOINT ["sh", "-c", "java ${JAVA_OPTS} ${AF_PORTFOLIO_JVM_EXTRA_OPTS:--XX:MaxRAM=512m -XX:MaxMetaspaceSize=192m} -jar /app.jar"]


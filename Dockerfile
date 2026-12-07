# One image: the API plus the built UI. Tests are not run here; CI runs them before building.
FROM node:24-alpine AS ui
WORKDIR /ui
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.10.0-eclipse-temurin-27 AS jar
WORKDIR /src
COPY backend/pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY backend/src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 ledgerflow
WORKDIR /app
COPY --from=jar /src/target/ledgerflow-*.jar app.jar
COPY --from=ui /ui/dist ui/
USER ledgerflow
# Binds all interfaces inside the container only; compose publishes the port on 127.0.0.1.
ENV LEDGERFLOW_BIND=0.0.0.0 LEDGERFLOW_UI=file:/app/ui/
EXPOSE 8090
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]

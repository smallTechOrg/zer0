# zer0 image for Cloud Run. Built by Cloud Build (`gcloud run deploy --source .`); see deploy/deploy.sh.

# The zer0.smalltech.in website: static Next.js export of web/code (git submodule smallTechOrg/zer0-frontend-web).
# Node version: the one zer0-frontend-web's GitHub Pages workflow used (.github/workflows/setup-node).
FROM node:22.16.0-bookworm-slim AS web
WORKDIR /site
COPY web/ ./
RUN test -f code/package.json || { echo "ERROR: web/ is empty: the zer0-frontend-web submodule is not checked out." \
      "Run: git submodule update --init --recursive" >&2; exit 1; }
WORKDIR /site/code
# Read by the old chat widget / leads dashboard only; nothing in the current site uses it, and the live GitHub Pages
# build had no value compiled in. Kept so a page that needs it again can get it: --build-arg NEXT_PUBLIC_API_URL=...
ARG NEXT_PUBLIC_API_URL=""
ENV NEXT_PUBLIC_API_URL=${NEXT_PUBLIC_API_URL} NEXT_TELEMETRY_DISABLED=1
RUN npm ci --no-audit --no-fund && npx next build && test -f out/index.html

FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
# Dependencies first (cached layer until pom.xml changes). go-offline is best effort: the real build below
# downloads anything it missed.
COPY pom.xml mvnw ./
COPY .mvn .mvn
RUN chmod +x mvnw && (./mvnw -B -q dependency:go-offline || true)
COPY src src
# The website goes into the jar at classpath:/site/ (StaticSite serves it).
COPY --from=web /site/code/out src/main/resources/site
RUN ./mvnw -B -DskipTests package \
    && find target -maxdepth 1 -name '*.jar' ! -name '*.original' -exec cp {} /build/zer0.jar \;

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 --no-create-home zer0
WORKDIR /app
COPY --from=build /build/zer0.jar /app/zer0.jar
# The app writes only to /tmp (Tomcat scratch space). Memory settings leave headroom inside Cloud Run's 1 GiB.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
USER zer0
EXPOSE 8080
# Cloud Run injects PORT; the app reads it.
ENTRYPOINT ["java", "-jar", "/app/zer0.jar"]

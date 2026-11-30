# Base images are pinned by digest (multi-arch index; Dependabot can bump them).
# Built with the project's own Gradle wrapper, so the image uses the same Gradle
# as a local ./gradlew (gradle/wrapper/gradle-wrapper.properties).
FROM eclipse-temurin:25-jdk@sha256:ce2ef9d2d67a68de5e196d4de9d743327c44a10b57fe02ec39f572c652cacfd3 AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY src ./src
# gradlew is mode 644 in git.
RUN chmod +x gradlew && ./gradlew installDist --no-daemon

FROM eclipse-temurin:25-jre@sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa
# A fixed non-root user (1000 is taken by the image's "ubuntu" user). /data is
# created owned by it, so a fresh named volume mounted there inherits that owner.
# A volume first written by the old root container must be chowned once, see
# server/README.md.
RUN groupadd --system --gid 10001 markera \
 && useradd --system --uid 10001 --gid markera --no-create-home --shell /usr/sbin/nologin markera \
 && mkdir -p /data \
 && chown markera:markera /data
WORKDIR /app
COPY --from=build /src/build/install/server ./
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["/app/bin/server"]

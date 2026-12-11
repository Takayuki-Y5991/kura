# Datomic Pro transactor on dev storage (H2 inside the transactor), for local development only.
FROM eclipse-temurin:21-jdk
ARG DATOMIC_VERSION=1.0.7745
# Datomic publishes no checksum for the zip: this SHA-256 is pinned from the download of
# 2026-12-11, so the build fails if the file at the URL ever changes. Change both with the version.
ADD --checksum=sha256:60ac6bc5f04fefb85a5aeef6a5e6c5369c5a880ca6b9f205e00a12719e7bd2dc https://datomic-pro-downloads.s3.amazonaws.com/${DATOMIC_VERSION}/datomic-pro-${DATOMIC_VERSION}.zip /tmp/datomic.zip
RUN cd /opt && jar xf /tmp/datomic.zip && rm /tmp/datomic.zip \
 && mv datomic-pro-${DATOMIC_VERSION} datomic && chmod +x datomic/bin/*
WORKDIR /opt/datomic
COPY transactor.properties config/transactor.properties
EXPOSE 4334 4335 4336
CMD ["bin/transactor", "config/transactor.properties"]

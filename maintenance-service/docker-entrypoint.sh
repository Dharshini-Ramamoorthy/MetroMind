#!/bin/sh
set -eu

mkdir -p /app/cof-uploads
chown -R kmrl:kmrl /app/cof-uploads

exec su-exec kmrl:kmrl java -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -jar /app/app.jar

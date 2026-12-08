#!/bin/sh
# One image, four commands:
#   serve            the API (default)
#   load [args]      the connector: extract from EIA, then rebuild the model (e.g. load --full)
#   model            rebuild the model from the stored raw data
#   sql <file|SQL>   run SQL against the stored data and print the result
set -e

case "${1:-serve}" in
  serve)
    # shellcheck disable=SC2086  # JAVA_OPTS is meant to be split into separate flags
    exec java $JAVA_OPTS -jar /app/app.jar
    ;;
  load)  main=io.outageexplorer.connector.ConnectorCli ;;
  model) main=io.outageexplorer.model.ModelCli ;;
  sql)   main=io.outageexplorer.tools.SqlCli ;;
  *)
    # anything else is run as given, e.g. `docker compose run --rm api sh`
    exec "$@"
    ;;
esac
shift

# The jar is a Spring Boot executable jar: its classes sit under BOOT-INF, so a plain
# `java -cp app.jar SomeClass` cannot see them. PropertiesLauncher sets up that classpath and
# then starts the class named in loader.main.
# shellcheck disable=SC2086
exec java $JAVA_OPTS -cp /app/app.jar -Dloader.main="$main" \
  org.springframework.boot.loader.launch.PropertiesLauncher "$@"

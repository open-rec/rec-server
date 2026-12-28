#!/bin/bash
# Grow the Linux descriptor table before the JVM creates threads. On some hosts
# growing it in accept4 can also stall JVM threads that open files at a safepoint.
# Bash closes the temporary descriptor when the builtin returns. exec preserves
# the table capacity and makes Java PID 1.
limit=$(ulimit -Sn)
if [[ $limit == unlimited ]] || (( limit >= 1024 )); then
    : 1023</dev/null || echo "Could not preallocate the descriptor table" >&2
fi

exec java -Dopenrec.operation.plugin=/opt/openrec/plugins/rec-contrib.jar \
    -jar /opt/openrec/rec-server.jar "$@"

#!/QOpenSys/usr/bin/sh

# JVM options are collected one at a time so that each can carry a comment explaining why it is set.
JVM_OPTS=""

# Generational GC. Query results are allocated as many short-lived row/cell objects that are garbage as soon as
# the reply is sent, which is what a generational collector handles best. Its concurrent mark also keeps
# old-generation pauses short, and pauses matter because every connected client waits on the same JVM.
# Stated explicitly so a different default on another JVM level does not change the behavior.
JVM_OPTS="$JVM_OPTS -Xgcpolicy:gencon"

# Maximum heap. This is a ceiling, not an allocation: the heap only grows as far as collections require. It is
# sized to leave room for many concurrent large fetches, since running out of heap fails every connection.
# Set MAPEPIRE_MAX_GC (for example 4g or 2048m) to override the 16g default.
if [ -n "$MAPEPIRE_MAX_GC" ]; then
    JVM_OPTS="$JVM_OPTS -Xmx$MAPEPIRE_MAX_GC"
else
    JVM_OPTS="$JVM_OPTS -Xmx16g"
fi

# Initial heap. Starting larger than 256M avoids repeated heap growth (and the pauses that come with it) while
# the first large result sets are being fetched.
JVM_OPTS="$JVM_OPTS -Xms1g"

# Initial nursery (new space) size. A larger nursery lets the row objects of an in-flight block die in place
# instead of being promoted to the old generation, which is the biggest GC lever for this workload.
JVM_OPTS="$JVM_OPTS -Xmns512m"

# Maximum nursery size. Caps nursery growth so the old generation keeps enough of the heap for longer-lived
# data, such as the cursors and prepared statements that connections hold open until they are closed.
JVM_OPTS="$JVM_OPTS -Xmnx4g"

QIBM_JAVA_STDIO_CONVERT=N QIBM_PASE_DESCRIPTOR_STDIO=B QIBM_USE_DESCRIPTOR_STDIO=Y QIBM_MULTI_THREADED=Y exec /QOpenSys/QIBM/ProdData/JavaVM/jdk80/64bit/bin/java $JVM_OPTS -jar $(/QOpenSys/usr/bin/dirname $0)/../lib/mapepire/mapepire-server.jar $*

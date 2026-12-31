# Deploy a PerlOnJava application

Build PerlOnJava with `make` or start with a release JAR. The examples below use
a Java 24 JDK to package the application and a Java 24 or newer runtime to run
it. Replace the source JAR path with the path to your built or downloaded JAR.

## Run from the filesystem

Create a script and a module in the same project directory.

```sh
mkdir -p example-app/app/lib/Example
cd example-app
cat > app/lib/Example/App.pm <<'PERL'
package Example::App;
use strict;
use warnings;

sub greeting {
    my ($name) = @_;
    return 'Hello, ' . ($name // 'world') . '!';
}

1;
PERL

cat > app/hello.pl <<'PERL'
use strict;
use warnings;
use Example::App;

print Example::App::greeting($ARGV[0]), "\n";
1;
PERL

jperl -I app/lib app/hello.pl Perl
```

The command prints `Hello, Perl!`. With this layout, `-I app/lib` puts the
application's library directory first in `@INC`. PerlOnJava then searches
`PERL5LIB` when taint mode is off, the user installation directory
`$PERLONJAVA_HOME/lib` (by default `~/.perlonjava/lib`), and the bundled
library in the JAR. Putting the application and its modules on disk lets you
update them without rebuilding the JAR.

## Package the application in one JAR

PerlOnJava maps the JAR's `lib/` directory to the
`jar-resource:/PERL5LIB` entry in `@INC`. The packaging script below adds
`lib/Example/App.pm` and `lib/hello.pl` to a copy of the runtime JAR. A
small Java launcher becomes the manifest's main class. It asks PerlOnJava to
require the script and forwards arguments into Perl's `@ARGV`.

From the example project directory, create the packaging script.

```sh
cat > package-app.sh <<'SH'
#!/bin/sh
set -eu

runtime_jar=${1:?Usage: package-app.sh RUNTIME_JAR [OUTPUT_JAR]}
output_jar=${2:-app.jar}
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT

mkdir -p "$stage/classes/lib"
cp -R app/lib/. "$stage/classes/lib/"
cp app/hello.pl "$stage/classes/lib/hello.pl"

cat > "$stage/AppMain.java" <<'JAVA'
package example;

import org.perlonjava.app.cli.Main;

public final class AppMain {
    public static void main(String[] args) {
        String[] perlArgs = new String[args.length + 3];
        perlArgs[0] = "-e";
        perlArgs[1] = "require 'hello.pl'";
        perlArgs[2] = "--";
        System.arraycopy(args, 0, perlArgs, 3, args.length);
        Main.main(perlArgs);
    }
}
JAVA

javac --release 24 -cp "$runtime_jar" -d "$stage/classes" "$stage/AppMain.java"
cp "$runtime_jar" "$output_jar"
jar --update --file "$output_jar" --main-class example.AppMain -C "$stage/classes" .
SH

cp /path/to/perlonjava.jar perlonjava.jar
sh package-app.sh perlonjava.jar
java -jar app.jar Container
```

The last command prints `Hello, Container!`.

To include pure-Perl dependencies, install them with [jcpan](using-cpan-modules.md)
into an isolated `PERLONJAVA_HOME` and copy their installed Perl files into
`app/lib/` before packaging. Include any files those modules load at runtime,
and check their redistribution terms. Modules that require native extensions,
external executables, or filesystem paths need their own deployment setup.

```sh
PERLONJAVA_HOME="$PWD/cpan" jcpan install Text::Glob
cp -R cpan/lib/. app/lib/
sh package-app.sh perlonjava.jar
java -cp app.jar org.perlonjava.app.cli.Main -MText::Glob=match_glob \
    -e 'print match_glob("*.pl", "hello.pl") ? "match\n" : "no match\n"'
```

The last command prints `match`.

## Deploy in Docker

Keep `perlonjava.jar`, `package-app.sh`, and `app/` in the build context.
This Dockerfile assembles the application in a JDK stage and copies only the
resulting JAR into the runtime image. See the [Docker guide](../getting-started/docker.md)
for running the PerlOnJava development image.

```dockerfile
FROM eclipse-temurin:24-jdk AS builder
WORKDIR /build
COPY perlonjava.jar package-app.sh ./
COPY app/ app/
RUN sh package-app.sh perlonjava.jar

FROM eclipse-temurin:24-jre AS runtime
WORKDIR /opt/app
COPY --from=builder /build/app.jar .
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/opt/app/app.jar"]
```

Save that file as `Dockerfile` and run the example.

```sh
docker build --target runtime -t perlonjava-example .
docker run --rm perlonjava-example Docker
```

The container prints `Hello, Docker!`. To include a separate
[JDBC driver](database-access.md), put its JAR in `drivers/` and append
the following stage. Build with `--target runtime-jdbc` to include it.
Java's `-jar` option ignores a separately supplied classpath, so this stage
names the application's main class explicitly.

```dockerfile
FROM runtime AS runtime-jdbc
COPY drivers/ /opt/app/drivers/
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-cp", "/opt/app/app.jar:/opt/app/drivers/*", "example.AppMain"]
```

## Package a PSGI server

The [PSGI example application](../../examples/http_server_plack/README.md)
shows routing, JSON responses, and streaming. To exercise the packaging
recipe with a minimal server, replace the example's `app/hello.pl` with
the following script.

```sh
cat > app/hello.pl <<'PERL'
use strict;
use warnings;
use Example::App;
use Plack::Handler::Netty;

my $server = Plack::Handler::Netty->new(
    host => $ENV{BIND_ADDRESS} // '127.0.0.1',
    port => $ENV{PORT} // 5000,
);
$server->run(sub {
    return [200, ['Content-Type' => 'text/plain'],
        [Example::App::greeting('PSGI') . "\n"]];
});
1;
PERL

sh package-app.sh perlonjava.jar
java -jar app.jar
```

In another terminal, `curl --fail http://127.0.0.1:5000/` prints
`Hello, PSGI!`. For Docker, rebuild with the same Dockerfile and set the
container bind address when starting it.

```sh
docker build --target runtime -t perlonjava-example .
docker run --rm -p 127.0.0.1:5000:5000 -e BIND_ADDRESS=0.0.0.0 perlonjava-example
```

The same `curl` command works against the published port.

## Run the server under systemd

On a Linux host with Java on `/usr/bin/java`, install the PSGI JAR so the
service can read it. Save the unit as `/etc/systemd/system/perlonjava-app.service`.

```sh
sudo install -D -m 0644 app.jar /opt/perlonjava-app/app.jar
```

```ini
[Unit]
Description=PerlOnJava example PSGI server
After=network.target

[Service]
Type=simple
DynamicUser=yes
WorkingDirectory=/opt/perlonjava-app
Environment=PORT=5000
ExecStart=/usr/bin/java -Xms64m -Xmx512m -jar /opt/perlonjava-app/app.jar
Restart=on-failure
RestartSec=2s
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target
```

Start the service and verify its response.

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now perlonjava-app.service
curl --fail http://127.0.0.1:5000/
sudo journalctl -u perlonjava-app.service -n 25
```

The HTTP response is `Hello, PSGI!`. Adjust the JVM heap flags to fit the
application and the host's available memory. Use the same foreground Java
command in a different process manager and direct standard output and error
to its logging system.

# Dancer2 on PerlOnJava

This example runs a Dancer2 PSGI app through PerlOnJava's
`Plack::Handler::Netty`. The `/` route returns a greeting, and `/hello/:name`
demonstrates a route parameter.

## Install Dancer2

Install Dancer2 and its prerequisites into the active PerlOnJava home:

```bash
./jcpan -T Dancer2
```

## Run the server

From the repository root:

```bash
DANCER2_PORT=5098 timeout 180 ./jperl examples/dancer2/server.pl
```

In another terminal, try both routes:

```bash
curl http://127.0.0.1:5098/
curl http://127.0.0.1:5098/hello/perl
```

## Smoke test

The smoke test exercises the PSGI app directly without starting a server:

```bash
timeout 90 ./jperl examples/dancer2/smoke-test.pl
```

It loads `app.psgi` and exercises both routes through `Plack::Test`.

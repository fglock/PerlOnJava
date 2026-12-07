# Examples Directory

This directory contains sample Perl scripts that demonstrate various features and capabilities of Perl.
These scripts are intended to serve as examples and reference material for developers.

Featured example:

- [`dancer2/`](dancer2/) — a Dancer2 PSGI app served by
  `Plack::Handler::Netty`, with a route-parameter smoke test.
- [`pagi/`](pagi/) — an asynchronous HTTP application running on
  `PAGI::Server` with PerlOnJava's native `async`/`await` support.
- [`mojolicious/`](mojolicious/) — a loopback task board with JSON routes and
  a timer-driven chunked activity feed, installed through `jcpan`.
- [`threads/`](threads/) — isolated ithread create/join and shared
  lock/condition workflows, with self-checking scripts that also run on
  standard threaded Perl.

Note:

- The Perl scripts in this directory are not part of the automated test suite.
  They are provided for educational and illustrative purposes.

- Automated tests for Perl scripts are located in the src/test/resources directory.
  These test files are executed during `make` to ensure the correctness of the Perl code.

- To run the automated tests manually, use `make`.

  This compiles the Java code, runs the Java and Perl tests, and generates test reports.

- Ensure that any new Perl scripts added to the src/test/resources directory follow the project's testing conventions.

- If you add new example scripts to this directory, consider documenting their purpose and usage to help other developers.

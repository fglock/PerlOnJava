# PerlOnJava Documentation

User-facing documentation for PerlOnJava.

## Getting Started

New to PerlOnJava? Start here:

- **[Quick Start Guide](getting-started/quickstart.md)** - Get running in 5 minutes
- **[Installation](getting-started/installation.md)** - Build and setup instructions
- **[Docker](getting-started/docker.md)** - Run PerlOnJava in containers
- **[One-liners](getting-started/oneliners.md)** - Practical Perl examples

## Guides

How-to guides for common tasks:

- **[Application Deployment](guides/deployment.md)** - Package applications and run them in containers or under systemd
- **[Database Access](guides/database-access.md)** - Using DBI with JDBC drivers
- **[Web Server (PSGI)](../examples/http_server_plack/README.md)** - Run web apps with Plack::Handler::Netty
- **[Java Integration](guides/java-integration.md)** - Call Perl from Java (JSR-223)
- **[Using CPAN Modules](guides/using-cpan-modules.md)** - Install and use CPAN modules
- **[CPAN Distroprefs](guides/cpan-distroprefs.md)** - Maintain bundled CPAN install/test overrides
- **[Module Porting](guides/module-porting.md)** - Port Perl modules to PerlOnJava

## Reference

Technical reference documentation:

- **[Feature Matrix](reference/feature-matrix.md)** - What Perl features are implemented
- **[Bundled Modules](reference/bundled-modules.md)** - Complete list of included modules
- **[XS Compatibility](reference/xs-compatibility.md)** - XS modules and Java implementations
- **[CLI Options](reference/cli-options.md)** - Command-line reference
- **[Perl Threads](reference/threads.md)** - Ithreads, shared storage, carrier policy, resources, and testing
- **[Runtime Configuration](reference/configure.md#runtime-thread-configuration)** - Thread capability flags and execution mode
- **[Memory Management](reference/memory-management.md)** - JVM GC, deterministic destruction, weak references, and threads
- **[Testing](reference/testing.md)** - Test suite information
- **[Architecture](reference/architecture.md)** - How PerlOnJava works

## About

Project information:

- **[Why PerlOnJava?](about/why-perlonjava.md)** - Project goals and use cases
- **[Technical FAQ](faq/README.md)** - Architecture trade-offs, compatibility boundaries, and benchmarks
- **[Project Status and Roadmap](about/roadmap.md#current-project-status)** - Current development phase, priorities, and future plans
- **[Changelog](about/changelog.md)** - Release history
- **[Support](about/support.md)** - Get help and contribute
- **[Resources](about/resources.md)** - External links and references

## Security

- **[Security Policy](../SECURITY.md)** - Reporting vulnerabilities and security considerations

## For Contributors

Looking to contribute? See:

- **[CONTRIBUTING.md](../CONTRIBUTING.md)** - Contribution guidelines
- **[Issue Reporting and Triage](guides/issue-triage.md)** - Proposed classification, ownership, and planning workflow
- **[dev/](../dev/)** - Developer documentation and internal architecture
- **[Joni Callout Fork](design/joni-callout-fork.md)** - Vendored regex engine design and implementation contract

## Finding What You Need

**"How do I...?"** → Start with [Guides](guides/)

**"What features are supported?"** → See [Feature Matrix](reference/feature-matrix.md)

**"How does it work?"** → Read [Architecture](reference/architecture.md)

**"Is the project active, and what's next?"** → Check [Project Status and Roadmap](about/roadmap.md#current-project-status)

**"I want to contribute"** → Read [CONTRIBUTING.md](../CONTRIBUTING.md)

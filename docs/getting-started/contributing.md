# How to Contribute

Apitomy Axiom is open source under the Apache License 2.0. We welcome contributions of all
kinds — bug reports, feature requests, documentation improvements, and code contributions.

## Getting Involved

- **Report bugs or request features** on
  [GitHub Issues](https://github.com/Apitomy/apitomy-axiom/issues)
- **Read the contributing guide** at
  [CONTRIBUTING.md](https://github.com/Apitomy/apitomy-axiom/blob/main/CONTRIBUTING.md)
  for development setup, coding conventions, and pull request guidelines
- **Review the README** at
  [README.md](https://github.com/Apitomy/apitomy-axiom/blob/main/README.md) for an
  overview of the project structure and build instructions

## Building from Source

To build and run Axiom for development, you'll need:

- **Java 25+**
- **Maven 3.9+**
- **Node.js 20.19+ or 22.12+** and **npm** (for the UI)

```bash
git clone https://github.com/Apitomy/apitomy-axiom.git
cd apitomy-axiom
./dev.sh
```

This builds the backend, then starts it together with the Vite UI dev server on
`http://localhost:9191` (backend on `http://localhost:9090`). See
[Running Axiom](running-axiom.md#running-from-source) for the `dev.sh` options and the
[README](https://github.com/Apitomy/apitomy-axiom/blob/main/README.md) for full build
instructions and development workflow details.

# Changelog

This file contains all the notable changes done to the Ballerina WebSub package through the releases.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- Upgrade Jackson to 2.18.11 and proton-j to 0.35.0 to address CVE-2026-89407, CVE-2026-89425, CVE-2026-91776, CVE-2026-91777 and CVE-2026-66274.

- Report the underlying `ASB Error: MESSAGING_ENTITY_NOT_FOUND` when receiving from a non-existent queue or subscription, instead of the generic "receiver client is terminated" error.

### Changed

- Move to Ballerina Swan Lake Update 14 (2201.14.2) and Java 25
- [Refresh `Dependencies.toml` to the latest patch versions of the Ballerina standard library dependencies](https://github.com/ballerina-platform/ballerina-library/issues/9645)

### Added

- Emit the standard `event_*` metrics
- Propagate the trace context through message application properties
- Add the standard event-integration tags to Azure Service Bus spans
- Link received and settled messages to the spans that published them

## [3.10.2] - 2026-09-29

### Fixed

- Upgrade Jackson dependencies to 2.18.10 to address CVE-2026-68497, CVE-2026-19032, and CVE-2026-83557 in jackson-databind.

- Upgrade Azure Service Bus SDK to 7.17.7 and AMQP core to 2.9.12 to handle idle connection errors without Reactor dropped-error logs.

### Changed

- [Improve ASB administrator client to return errors with specific details](https://github.com/ballerina-platform/ballerina-library/issues/8727)

## [3.9.2] - 2026-05-12

### Fixed
- [Fix `updateRule` not applying filter and action changes due to incorrect field extraction from nested `SqlRule` record](https://github.com/ballerina-platform/ballerina-library/issues/8730)

## [3.9.1] - 2024-08-07

#### Fixed

- [Resolve conflicting JAR warning with netty-codec](https://github.com/ballerina-platform/ballerina-library/issues/8135)

## [3.8.2] - 2024-10-01

### Fixed

- [Application written with `ballerina/asb` connector gives a conflicting JAR warning with `netty-buffer` and `jackson-annotations`](https://github.com/ballerina-platform/ballerina-library/issues/7061)

## [3.8.1] - 2024-09-30

### Fixed

- [When importing `ballerinax/asb` to package, a conflicting JAR warning is getting printed](https://github.com/ballerina-platform/ballerina-library/issues/7052)

### Changed

- [Implement ASB sender/receiver client actions in a non-blocking way](https://github.com/ballerina-platform/ballerina-library/issues/4982)
- [Improve Azure service bus administrator client actions to work in a non-blocking manner](https://github.com/ballerina-platform/ballerina-library/issues/6603)

## [3.8.0] - 2024-05-31

### Added

- [Add the listener-service implementation of the Azure service-bus connector](https://github.com/ballerina-platform/ballerina-library/issues/6495)

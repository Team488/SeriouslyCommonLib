# Seriously Common Lib for FRC

[![Build](https://github.com/Team488/SeriouslyCommonLib/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/Team488/SeriouslyCommonLib/actions/workflows/build.yml)
[![Latest release](https://img.shields.io/github/v/release/Team488/SeriouslyCommonLib?label=release)](https://github.com/Team488/SeriouslyCommonLib/releases/latest)

## Up-Front Warning

This repository is still very much a work in progress! There are chunks of code and build steps missing here that would probably block you from directly integrating this into your robot. 

It's getting more complete every week, but as it stands, we recommend that you use parts of this repository rather than the whole of it - taking individual classes, or using the design as inspiration, rather than seeing it as a stable platform for robot development.

## What is it?

Seriously Common Lib is a collection of common solutions to robot problems that FRC teams face while using WPILib and Java. It attempts to streamline basic functionality, provide the framework for more advanced programs, and promote clean and well-written code. It functions primarily as a wrapper around WPILib which allows the robot code to run separately from the robot-specific library and HAL, enabling unit tests that can be run on a PC or CI server.

For new teams that are haven't done much advanced programming before, this library has all the core code that is needed to get a robot running with advanced functionality without having to write the core systems from scratch. For more advanced teams, the common lib gives you a solid foundation of all the basics to start building your robot code on top of. You don't need to use the pre-built drive system or any of the other parts of the library if you don't want to; it's all modular.

## Who's working on it?
SeriouslyCommonLib started as a separation of the commonly-written sections of code from FRC team 488 Xbot. We wanted to write re-usable code that could significantly decrease the time it took to get started in subsequent years. We had also been looking for a way to write unit tests for our robot code, which required us to write a fairly large amount of code that we didn't want to re-write each year. In doing so, we developed loads of useful utilities and wrappers and kept them separate from our season code so that we could publish it when we had the time.

We plan to continue maintaining this codebase throughout upcoming years as we develop new functionality and find areas to fix and improve.

## What does it do?
### Main features
- **Fully testable** We have wrappers for the robot-specific classes that WPILib provies. This means that every class can be run on a development PC, using mock implementations and factories. Your tests run all the same code that gets deployed to the robot.
- **Persistent, configurable Tunables** The library integrates WPILib Tunables with persistent
  storage, dashboard publication, AdvantageKit logging, and replay support.
- **Detailed logging** Every class logs with a specific message and error level when something important happens (using log4j). You can modify the logging priority threshold for the program as a whole or for specific classes, depending on the verbosity of the desired logging.
- **Re-usable utilities**  Our math utilities, logic helpers, and various number containers (such as the `XYPair`for vectors or points) contain loads of re-usable logic that's useful throughout a robot program.
- **Robots never give up** It's always painful when your robot code crashes in a competition and you lose control of your robot. Although it's always best to write safe code, our scheduler wrapper keeps commands running even after an exception is thrown.
- **Pre-written drive system** We have written a drive system implementation and included it in the commom lib to make it as easy as possible to get started writing code with minimal effort.
- **Tilt detection** The common lib includes drive system helpers to attempt to counteract the acceleration of a tilting robot. If it's enabled and the robot starts to fall over, the tilt detection will kick in and attempt to right itself.
- **Enhanced autonomous capabilities** We're working on the infrastructure required to allow you to write JavaScript code which executes as a WPILib command. This means that you can write small snippets of code that execute synchronously from their point of view while still allowing the scheduler and other robot functionality to run as normal.

## How do I get started?

If you want to jump in, a good place to start is our [robot template](https://github.com/Team488/FRCRobotTemplate). It includes all the configuration, build scripts, and boilerplate needed to start adding functionality. We hope to develop full documentation, but in the meantime, feel free to open issues on this repo to ask us questions and provide feedback. 
You can also take a look at the [generated documentation](https://team488.github.io/SeriouslyCommonLib/).

### Using SeriouslyCommonLib in a robot project

Every merge to `main` is published as a [GitHub release](https://github.com/Team488/SeriouslyCommonLib/releases)
tagged with its version (e.g. `20261107.193005`). Gradle can download the jar straight from the release,
with no Maven feed or credentials needed:

```groovy
def SeriouslyCommonLibVersion = '20261107.193005' // pick a tag from the releases page

repositories {
    ivy {
        name = 'SeriouslyCommonLibReleases'
        url = 'https://github.com/Team488/SeriouslyCommonLib/releases/download/'
        patternLayout { artifact '[revision]/[module]-[revision](-[classifier]).[ext]' }
        metadataSources { artifact() }
        content { includeGroup 'xbot.common' }
    }
}

dependencies {
    implementation "xbot.common:SeriouslyCommonLib:${SeriouslyCommonLibVersion}"
}
```

Versions must be pinned exactly; ranges like `+` or `latest.release` don't work against release URLs.
Older versions (before the move to GitHub releases) remain on the XBot Azure Artifacts feed.

## How's development going?

We are currently in the process of modifying this library to get it ready as a robot platform. We plan to build on top of it in upcoming seasons to add functionality and fix bugs. Currently, it should be fully functional for testing using the template project, but there isn't much documentation available. More to come soon!

### We'd love some help!

Although we do plan to maintain this library for use in our own robots, we'd love to recieve help with fixing bugs, adding new features, and finding issues that we need to look at. If your team uses the library, we'd love for you to open issues on GitHub as you find them. And if you're feeling adventurous, we welcome PRs too.

Before sending a PR, run `git config core.hooksPath githooks` once per clone so your commits get
auto-formatted to match the project's style. See [AGENTS.md](AGENTS.md) for full build, test, and
formatting instructions.

## Telemetry

Running robot code sends Log4j messages and selected AdvantageKit values to an OpenTelemetry collector over
OTLP/HTTP. It goes to `http://localhost:4318` in the simulator and `http://otel.local:4318` on a robot. Set the
`OtelEndpoint` robot Preference to use another address, or to `off` to disable it. Running without a collector is
fine. Unit tests and log replay send nothing.

To export more values, override `BaseRobot.getTelemetryMetricPrefixes()`.

Robot projects download this library without its dependencies, so they must declare the `io.opentelemetry`
dependencies listed in `build.gradle`.

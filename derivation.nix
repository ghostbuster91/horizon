{ scala-cli-nix, temurin-bin-21 }:

# `horizon` — the one binary (api | worker | upload | repo | token | login | lsp | mcp),
# built by running real sbt offline in the sandbox against `scala.lock.json`.
# Regenerate the lockfile with `scn lock-sbt` after changing dependencies, plugins,
# modules or source files: an unlocked artifact fails the build, it is never fetched.
#
# The version stays the build's own default: sbt names the jar after it, and the
# lockfile records that jar's path (`modules.cli.packageBin`), so setting
# HORIZON_VERSION here would make the install step look for a file that is not there.
let
  # The sandbox build needs the same JDK the devShell and the Docker image use.
  sbtNix = scala-cli-nix.override { openjdk = temurin-bin-21; };
in
sbtNix.buildSbtApp {
  pname = "horizon";
  version = "0.1.0-SNAPSHOT";
  src = ./.;
  module = "cli";
  lockFile = ./scala.lock.json;
  # Smithy4s codegen reads these during `compile`; the lockfile lists only `.scala`
  # sources and resource dirs, so they have to be named.
  extraSourceDirs = [
    "modules/lsp/src/main/smithy"
    "modules/mcp/src/main/smithy"
  ];
}

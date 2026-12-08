{ scala-cli-nix, temurin-bin-21, git }:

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
  # The api's jar carries the admin panel and the viewer, linked by resource generators
  # (ADR 0041, 0047), so sbt resolves both Scala.js modules too, though `cli` does not
  # `dependsOn` them.
  extraModules = [ "adminPanel" "codeViewer" ];

  # The launcher starts the JVM with a class-data-sharing archive of what an editor's or
  # an agent's session loads (`nix/cds-archive.sh`), which halves the startup of
  # `horizon lsp`, `horizon mcp` and `horizon mcp <tool>`. It is dumped here against the
  # jars' final paths, and the jars this build made are first given the modification time
  # the store will give them (1), since the archive checks it.
  #
  # The JVM's own log goes to stderr instead of its default, stdout, which is the protocol
  # of `lsp` and `mcp`: an archive that does not match (a hand-edited classpath, a jar
  # touched in place) is a warning there, and Horizon then starts without it.
  attrOverrides = attrs: _platform: attrs // {
    nativeBuildInputs = (attrs.nativeBuildInputs or [ ]) ++ [ git ];
    postInstall = (attrs.postInstall or "") + ''
      touch -d @1 $out/share/horizon/*.jar
      bash ${./nix/cds-archive.sh} $out/bin/horizon $out/share/horizon/horizon.jsa
      substituteInPlace $out/bin/horizon --replace-fail ' -cp ' \
        " -XX:SharedArchiveFile=$out/share/horizon/horizon.jsa -Xlog:disable -Xlog:all=warning:stderr -cp "
    '';
  };
}

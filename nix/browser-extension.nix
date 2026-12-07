{ scala-cli-nix, temurin-bin-21, nodejs, fetchurl, lib }:

# The Horizon browser extension (ADR 0035): GHE's file view made navigable from
# Horizon's index. Built offline in the Nix sandbox via `sbt browserExtension/packageExtension`
# against `scala.lock.json` — the same lockfile `derivation.nix` uses for `cli`.
#
# Outputs:
# - `out`: the unpacked WebExtension directory (`manifest.json`, `horizon.js`, ...),
#   ready for Chromium/Chrome (`--load-extension=${pkg}` or "Load unpacked") and
#   Firefox (`about:debugging` → "Load Temporary Add-on").
# - `zip`: `$zip/horizon-extension.zip`, the zipped WebExtension archive.
let
  sbtNix = scala-cli-nix.override { openjdk = temurin-bin-21; };
  lock = builtins.fromJSON (builtins.readFile ../scala.lock.json);
  launcherJar = fetchurl {
    inherit (lock.sbt.launcherJar) url sha256;
  };
  targetDir = builtins.dirOf lock.modules.browserExtension.packageBin;
in
sbtNix.buildSbtApp {
  pname = "horizon-browser-extension";
  version = "0.1.0-SNAPSHOT";
  src = ./..;
  module = "browserExtension";
  lockFile = ../scala.lock.json;
  # The static WebExtension assets (`manifest.json`, `options.html`, loader shims)
  # live under `src/main/extension`, outside sbt's `unmanagedResourceDirectories`.
  extraSourceDirs = [
    "modules/browser-extension/src/main/extension"
  ];

  # `buildSbtApp` targets runnable JVM apps (expecting a `mainClass`, `package` +
  # `makeWrapper`), and also passes `attrOverrides` to `passthru.tests.test`.
  # For the test derivation we just supply `nodejs` (Scala.js tests run in Node);
  # for the extension derivation we run `browserExtension/packageExtension` instead
  # and install its unpacked directory and zip archive without referencing `mainClass`.
  attrOverrides = attrs: _platform:
    if lib.hasSuffix "-test" (attrs.pname or "") then
      attrs // {
        nativeBuildInputs = (attrs.nativeBuildInputs or [ ]) ++ [ nodejs ];
      }
    else
      (builtins.removeAttrs attrs [ "meta" ]) // {
        outputs = [ "out" "zip" ];
        nativeBuildInputs = [ temurin-bin-21 ];
        buildInputs = [ ];
        buildPhase = ''
          runHook preBuild
          java -Xmx2G \
            -Dsbt.global.base=$SBT_SBTBOOT \
            -Dsbt.boot.directory=$SBT_BOOT \
            -Dsbt.ivy.home=$SBT_IVY \
            -Dsbt.offline=true \
            -Dsbt.supershell=false \
            -Dsbt.color=false \
            -jar ${launcherJar} \
            browserExtension/packageExtension < /dev/null
          runHook postBuild
        '';
        installPhase = ''
          runHook preInstall
          cp -r ${targetDir}/extension $out
          mkdir -p $zip
          cp ${targetDir}/horizon-extension.zip $zip/horizon-extension.zip
          runHook postInstall
        '';
      };
}

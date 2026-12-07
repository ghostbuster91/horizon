{
  description = "Cross-repository code intelligence over SCIP indexes";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
  # Builds the sbt project offline from `scala.lock.json` (see derivation.nix). The
  # sbt-support branch is where `lock-sbt` / `buildSbtApp` live.
  inputs.scala-cli-nix = {
    url = "github:ghostbuster91/scala-cli-nix/sbt-support";
    inputs.nixpkgs.follows = "nixpkgs";
  };

  outputs = { nixpkgs, scala-cli-nix, ... }:
    let
      systems = [ "x86_64-linux" "aarch64-linux" "x86_64-darwin" "aarch64-darwin" ];
      eachSystem = nixpkgs.lib.genAttrs systems;
    in
    {
      # `nix build .#cli` → result/bin/horizon. Every dependency is pinned by
      # `scala.lock.json`; regenerate it with `scn lock-sbt` (in the devShell) whenever
      # build.sbt, project/ or the set of source files changes.
      packages = eachSystem (system:
        let
          pkgs = import nixpkgs {
            inherit system;
            overlays = [ scala-cli-nix.overlays.default ];
          };
          cli = pkgs.callPackage ./derivation.nix { };
          browser-extension = pkgs.callPackage ./nix/browser-extension.nix { };
          extensionManifest = builtins.fromJSON
            (builtins.readFile ./modules/browser-extension/src/main/extension/manifest.json);
          firefoxAddonId = extensionManifest.browser_specific_settings.gecko.id;
        in {
          inherit cli browser-extension;
          default = cli;

          # The Firefox XPI package of the browser extension, in Mozilla's extension
          # directory layout for home-manager:
          # `programs.firefox.profiles.<name>.extensions.packages = [ inputs.horizon.packages.<system>.firefox-extension ]`
          # (or `pkgs.wrapFirefox`). The XPI is unsigned, so Firefox requires
          # `xpinstall.signatures.required = false` (Developer Edition, Nightly, ESR,
          # LibreWolf, Zen, ...); otherwise load `browser-extension` unpacked via
          # `about:debugging`.
          firefox-extension = pkgs.runCommand "horizon-firefox-extension" {
            inherit (browser-extension) version;
            passthru.addonId = firefoxAddonId;
          } ''
            dst="$out/share/mozilla/extensions/{ec8030f7-c20a-464f-9b0e-13a3a9e97384}"
            mkdir -p "$dst"
            cp "${browser-extension.zip}/horizon-extension.zip" "$dst/${firefoxAddonId}.xpi"
          '';

          # The Neovim plugin (editors/nvim) from the same commit as the binary, with its
          # default `cmd` pinned to this build's `horizon` (still overridable through
          # `setup({ cmd = ... })`). For home-manager:
          # `programs.neovim.plugins = [ inputs.horizon.packages.<system>.nvim-plugin ]`.
          # Built apart from `cli` rather than installed by it: `cli`'s source is
          # filtered down to what scala.lock.json lists. Its tests (`test/`) are not shipped.
          nvim-plugin = pkgs.vimUtils.buildVimPlugin {
            pname = "horizon-nvim";
            inherit (cli) version;
            src = pkgs.lib.fileset.toSource {
              root = ./editors/nvim;
              fileset = pkgs.lib.fileset.unions [ ./editors/nvim/lua ./editors/nvim/README.md ];
            };
            postPatch = ''
              substituteInPlace lua/horizon/init.lua \
                --replace-fail 'local HORIZON_BIN = "horizon"' \
                  'local HORIZON_BIN = "${cli}/bin/horizon"'
            '';
          };

          # The Claude Code plugin (editors/claude-plugin): `horizon mcp` as an MCP server,
          # pinned to this build's `horizon` (still overridable with $HORIZON_BIN). Pass it
          # with `claude --plugin-dir`, or list it in a home-manager plugin list:
          # `inputs.horizon.packages.<system>.claude-plugin`.
          claude-plugin = pkgs.runCommand "horizon-claude-plugin" { } ''
            cp -r ${./editors/claude-plugin} $out
            chmod -R u+w $out
            substituteInPlace $out/.claude-plugin/plugin.json \
              --replace-fail '"''${HORIZON_BIN:-horizon}"' '"''${HORIZON_BIN:-${cli}/bin/horizon}"'
          '';
        });

      devShells = eachSystem (system:
        let pkgs = import nixpkgs { inherit system; };
        in {
          default = pkgs.mkShell {
            # postgresql is here for the schema tests, which boot a throwaway cluster with
            # initdb/pg_ctl rather than mocking the database — the schema *is* the thing
            # under test (see modules/db). Pinned to 16, the minimum docs/spec.md §3
            # commits to, so a migration that quietly needs 17 fails here rather than in
            # production.
            #
            # garage is the S3 server the object-store tests run against (see
            # modules/object-store). docs/spec.md §3 originally said MinIO; nixpkgs now
            # marks minio insecure — unfixed CVEs, abandoned upstream — and points at
            # Garage as a replacement, so that is what we test against and what the spec
            # now recommends self-hosting.
            #
            # `garage_2`, not `garage`: the unversioned attribute is still 1.3.1, which
            # nixpkgs marks EOL and therefore refuses to build.
            #
            # openssl makes the certificate authority and server certificate for the
            # TLS-only Postgres the db tests boot: what they check is that Horizon refuses
            # an unverified server, which needs a real chain and a real hostname mismatch.
            #
            # nodejs runs the browser extension's tests: they are Scala.js, which sbt runs in
            # Node (ADR 0035).
            #
            # Neovim runs the Neovim plugin's tests, headless (`editors/nvim/test/run.sh`), and
            # is named by HORIZON_TEST_NVIM rather than put on PATH: there it would stand in
            # front of the editor you use, configuration and plugins, whenever the shell is on.
            #
            # `scn` (scala-cli-nix) regenerates scala.lock.json for `nix build .#cli`:
            # `scn lock-sbt`. Its package exists only on the systems its scala-cli fork
            # ships a binary for (x86_64-linux, aarch64-darwin).
            packages = [ pkgs.sbt pkgs.temurin-bin-21 pkgs.postgresql_16 pkgs.garage_2 pkgs.openssl pkgs.nodejs ]
              ++ pkgs.lib.optional (scala-cli-nix.packages.${system} ? default)
                scala-cli-nix.packages.${system}.default;
            HORIZON_TEST_NVIM = "${pkgs.neovim-unwrapped}/bin/nvim";
            shellHook = ''
              echo "horizon dev shell — 'sbt test'"
            '';
          };
        });
    };
}

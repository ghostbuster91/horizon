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
        in {
          inherit cli;
          default = cli;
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
            # `scn` (scala-cli-nix) regenerates scala.lock.json for `nix build .#cli`:
            # `scn lock-sbt`. Its package exists only on the systems its scala-cli fork
            # ships a binary for (x86_64-linux, aarch64-darwin).
            packages = [ pkgs.sbt pkgs.temurin-bin-21 pkgs.postgresql_16 pkgs.garage_2 pkgs.openssl ]
              ++ pkgs.lib.optional (scala-cli-nix.packages.${system} ? default)
                scala-cli-nix.packages.${system}.default;
            shellHook = ''
              echo "horizon dev shell — 'sbt test'"
            '';
          };
        });
    };
}

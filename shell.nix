{ pkgs ? import <nixpkgs> {} }:

let
  jdk = pkgs.jdk21;

  # Tools the test cluster's `bin/opensearch*` shell scripts rely on
  testClusterTools = with pkgs; [
    bash
    coreutils
    findutils
    gnugrep
    gnused
    gawk
    procps
    hostname
    which
  ];
in
pkgs.mkShell {
  packages = [
    jdk
    # buildSrc derives the plugin and OpenSearch versions from `git describe`
    pkgs.git
  ] ++ testClusterTools;

  # Used by Gradle and by OpenSearch build-tools for compiling and running test clusters
  JAVA_HOME = "${jdk.home}";
  RUNTIME_JAVA_HOME = "${jdk.home}";

  # Test clusters start OpenSearch with an empty environment, so there is no PATH
  # and NixOS has nothing in /usr/bin to fall back on. build.gradle.kts passes this on as PATH.
  TEST_CLUSTER_PATH = pkgs.lib.makeBinPath testClusterTools;
}

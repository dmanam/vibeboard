{
  # SPDX-License-Identifier: GPL-3.0-only
  description = "Development shell for Vibeboard: JDK and the Android SDK at the versions the Gradle files pin";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { self, nixpkgs }:
    let
      system = "x86_64-linux"; # the only Linux host Google ships the Android SDK for
      pkgs = import nixpkgs {
        inherit system;
        # using this shell means accepting the Android SDK license: https://developer.android.com/studio/terms
        config = { allowUnfree = true; android_sdk.accept_license = true; };
      };
      buildTools = "36.0.0"; # what the Android Gradle plugin picks when no buildToolsVersion is set
      sdk = (pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ "37.0" ];
        buildToolsVersions = [ buildTools ];
        includeNDK = true;
        ndkVersions = [ "28.0.13004108" "28.2.13676358" ]; # app, llm
        cmakeVersions = [ "3.31.6" ];
        includeEmulator = false;
        includeSystemImages = false;
        includeSources = false;
      }).androidsdk;
      androidHome = "${sdk}/libexec/android-sdk";
    in {
      devShells.${system}.default = pkgs.mkShell {
        packages = [ pkgs.jdk21 pkgs.git pkgs.python3 sdk ];
        # 21: the unit tests run Robolectric at SDK 36 (robolectric.properties), which needs it; the bytecode target stays 17 (Gradle files)
        JAVA_HOME = pkgs.jdk21.home;
        ANDROID_HOME = androidHome;
        ANDROID_SDK_ROOT = androidHome;
        # the aapt2 that Gradle downloads from Maven is not a NixOS binary: use the SDK's
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${androidHome}/build-tools/${buildTools}/aapt2";
      };
    };
}

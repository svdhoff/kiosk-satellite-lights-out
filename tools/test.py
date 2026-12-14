#!/usr/bin/env python3
"""Compile the SDK, plugin and tests on the JVM and run the tests."""
import os, subprocess, tempfile
from pathlib import Path
from android_sdk import android_platform

root = Path(__file__).resolve().parents[1]
sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'android-sdk')))
platform = android_platform(sdk, None)
with tempfile.TemporaryDirectory() as out:
    sources = [str(p) for d in ('sdk/src', 'src', 'tests') for p in (root / d).rglob('*.java')]
    subprocess.run(['javac', '--release', '8', '-cp', str(platform), '-d', out, *sources], check=True)
    subprocess.run(['java', '-ea', '-cp', out, 'nl.vandenhoff.lightsout.LightsOutTest'], check=True)

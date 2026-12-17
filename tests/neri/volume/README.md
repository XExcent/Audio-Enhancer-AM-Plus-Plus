# USB startup gain and replay mute test

On Linux with GCC, a JDK and the system libusb 1.0 runtime installed:

```sh
JAVA_HOME=/path/to/jdk tests/neri/volume/run.sh
```

This standalone harness uses the real native `fillPlayerTransfer` and PCM
pipeline. It checks that eight previously audible replay frames become zero
at software mute while all eight are counted as completed, and verifies that
starting at 10% gain after preparation at unity never exceeds 10% of the
known constant sample. No audio is played and no USB device is opened.

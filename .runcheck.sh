cd /d/work/openchat
export PYTHONPATH="D:/work/toolchain/pylib;D:/work/openchat/tools/openchatctl"
export OPENCHATCTL_GRADLE_HOME="D:/tools/gradle-8.14.2"
export OPENCHATCTL_JAVA_HOME="D:/tools/jdk21/jdk-21.0.13+9"
rm -f /tmp/devcheck.log
D:/tools/python313/python.exe -m openchatctl dev check > /tmp/devcheck.log 2>&1
echo "EXIT=$?" >> /tmp/devcheck.log

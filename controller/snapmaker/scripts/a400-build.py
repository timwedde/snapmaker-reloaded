Import("env")

# Arduino diagnostics embed __FILE__ in both images. Keep the framework path
# stable across different PlatformIO installations and checkout directories.
framework = env.PioPlatform().get_package_dir("framework-arduinoststm32")
env.Append(CCFLAGS=[f"-ffile-prefix-map={framework}=framework-arduinoststm32"])

if env["PIOENV"] == "snapmaker_controller2022":
    # The vector table must resolve USART2_IRQHandler to MarlinSerial.cpp's
    # DMA handler, so only rename the STM32 Arduino C implementation.
    env.Append(CFLAGS=["-DUSART2_IRQHandler=Arduino_USART2_IRQHandler"])

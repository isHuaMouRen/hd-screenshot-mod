# HD Screenshot

## Setup

For setup instructions, please see the [Fabric Documentation page](https://docs.fabricmc.net/develop/getting-started/creating-a-project#setting-up) related to the IDE that you are using.

## HD screenshots

Use `/hdscreenshot times <scale>` to capture a multiple of the current framebuffer size, or `/hdscreenshot size <width> <height>` to specify the output dimensions. The default F8 key captures at 4x.

Before allocating the output image, the mod estimates peak memory use and capture time. It cancels the capture when the estimate would leave less than 512 MiB or 20% of currently available system memory (whichever is larger), or less than 128 MiB of Java heap. Estimates are approximate; GPU memory availability cannot be queried reliably.

## License

This template is available under the CC0 license. Feel free to learn from it and incorporate it in your own projects.

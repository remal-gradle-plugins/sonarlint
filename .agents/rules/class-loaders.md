# Class Loaders

- **A custom `ClassLoader.loadClass` override must wrap its whole body in `synchronized (getClassLoadingLock(name))` and check `findLoadedClass(name)` before calling `findClass(name)`, BLOCKING.** Without the lock, two threads can define the same class concurrently; without the `findLoadedClass` check, even two sequential loads of the same name define it twice. Both throw `LinkageError: attempted duplicate class definition`.

package com.zenmanage.sdk.cache;

import java.nio.file.Path;
import java.time.Clock;

/** The caches of the SDK with a clock that a test controls. */
public final class TestCaches {
    private TestCaches() {
    }

    public static Cache inMemory(Clock clock) {
        return new InMemoryCache(clock);
    }

    public static Cache fileSystem(Path directory, Clock clock) {
        return new FileSystemCache(directory, clock);
    }
}

package android.util;

import java.util.Objects;

/**
 * Test-only shadow of android.util.Size. The unit-test
 * android.jar stub throws "not mocked" from getWidth(),
 * which would make the settings save/restore roundtrip
 * (base resolution included) untestable on the JVM.
 * Same public surface the app uses; never shipped,
 * test source set only.
 */
public final class Size {
    private final int mWidth;
    private final int mHeight;

    public Size(int width, int height) {
        mWidth = width;
        mHeight = height;
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Size)) return false;
        Size other = (Size) o;
        return mWidth == other.mWidth && mHeight == other.mHeight;
    }

    @Override
    public int hashCode() {
        return Objects.hash(mWidth, mHeight);
    }

    @Override
    public String toString() {
        return mWidth + "x" + mHeight;
    }
}

package com.samsung.android.sdk.healthdata;

/** Compile-only signature stub; the real interface ships inside Samsung Health. */
public interface HealthResultHolder<T extends HealthResultHolder.BaseResult> {
    class BaseResult {
        public static final int STATUS_SUCCESSFUL = 1;

        public int getCount() { throw new RuntimeException("stub"); }

        public int getStatus() { throw new RuntimeException("stub"); }
    }

    T await();
}

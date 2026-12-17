package com.samsung.android.sdk.healthdata;

import android.database.Cursor;
import android.os.Handler;

/** Compile-only signature stub; the real class ships inside Samsung Health. */
public class HealthDataResolver {
    public interface InsertRequest {
        class Builder {
            public Builder() { throw new RuntimeException("stub"); }

            public Builder setDataType(String type) { throw new RuntimeException("stub"); }

            public InsertRequest build() { throw new RuntimeException("stub"); }
        }

        void addHealthData(HealthData data);
    }

    public interface ReadRequest {
        class Builder {
            public Builder() { throw new RuntimeException("stub"); }

            public Builder setDataType(String type) { throw new RuntimeException("stub"); }

            public Builder setFilter(Filter filter) { throw new RuntimeException("stub"); }

            public Builder setProperties(String[] properties) { throw new RuntimeException("stub"); }

            public ReadRequest build() { throw new RuntimeException("stub"); }
        }
    }

    public abstract static class Filter {
        public static Filter in(String property, Object[] values) { throw new RuntimeException("stub"); }
    }

    public static class ReadResult extends HealthResultHolder.BaseResult {
        public Cursor getResultCursor() { throw new RuntimeException("stub"); }

        public void close() { throw new RuntimeException("stub"); }
    }

    public HealthDataResolver(HealthDataStore store, Handler handler) { throw new RuntimeException("stub"); }

    public HealthResultHolder<HealthResultHolder.BaseResult> insert(InsertRequest request) { throw new RuntimeException("stub"); }

    public HealthResultHolder<ReadResult> read(ReadRequest request) { throw new RuntimeException("stub"); }
}

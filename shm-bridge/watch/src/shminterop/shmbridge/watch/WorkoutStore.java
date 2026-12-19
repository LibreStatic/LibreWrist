package shminterop.shmbridge.watch;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Workout files: one JSON file per session, {@code <dir>/<uuid>.json} ({@link WorkoutCodec}), written
 * atomically (temporary file, then rename) so a crash leaves either the previous checkpoint or the new
 * one. Pure Java: the service passes {@code new File(getFilesDir(), "workouts")}.
 */
final class WorkoutStore {

    private final File dir;

    WorkoutStore(File dir) { this.dir = dir; }

    static String newId() { return UUID.randomUUID().toString(); }

    private File file(String id) {
        if (!isId(id)) throw new IllegalArgumentException("bad session id");
        return new File(dir, id + ".json");
    }

    /** Ids are UUIDs; anything else never maps to a path. */
    static boolean isId(String id) {
        return id != null && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    /** Writes the session (a checkpoint while in progress) and stamps {@code updatedMs}. */
    void save(WorkoutSession s, long nowMs) throws IOException {
        s.updatedMs = nowMs;
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("no workouts dir");
        File target = file(s.id);
        File tmp = new File(dir, s.id + ".json.tmp");
        Files.write(tmp.toPath(), WorkoutCodec.encode(s).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** The session, or null when the file is missing or unreadable. */
    WorkoutSession load(String id) {
        try {
            byte[] b = Files.readAllBytes(file(id).toPath());
            return WorkoutCodec.decode(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    void delete(String id) {
        //noinspection ResultOfMethodCallIgnored
        file(id).delete();
    }

    /** Ids of all session files, oldest file first. */
    List<String> ids() {
        File[] fs = dir.listFiles((d, n) -> n.endsWith(".json") && isId(n.substring(0, n.length() - 5)));
        List<String> out = new ArrayList<>();
        if (fs == null) return out;
        Arrays.sort(fs, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (File f : fs) out.add(f.getName().substring(0, f.getName().length() - 5));
        return out;
    }

    /** In-progress sessions, most recently written last. Unreadable files are skipped. */
    List<WorkoutSession> inProgress() {
        List<WorkoutSession> out = new ArrayList<>();
        for (String id : ids()) {
            WorkoutSession s = load(id);
            if (s != null && s.status.equals(WorkoutSession.IN_PROGRESS)) out.add(s);
        }
        return out;
    }

    /**
     * Closes every in-progress session except {@code keepId} (null: all) as finished with reason
     * {@code recovered}, ending at its last known activity. Call it when the exercise is no longer
     * active, or on a new start while another one owns it. Returns how many were closed.
     */
    int finishLeftovers(String keepId, long nowMs) {
        int n = 0;
        for (WorkoutSession s : inProgress()) {
            if (s.id.equals(keepId)) continue;
            s.finish(s.lastActivityMs(), WorkoutSession.END_RECOVERED);
            try {
                save(s, nowMs);
                n++;
            } catch (IOException ignored) {
                // Left as it is; the next start tries again.
            }
        }
        return n;
    }
}

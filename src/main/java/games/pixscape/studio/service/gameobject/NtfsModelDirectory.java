package games.pixscape.studio.service.gameobject;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** A synchronous NTFS directory observation. BasicFileAttributes lacks the separate change time on Windows. */
final class NtfsModelDirectory {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup KERNEL = SymbolLookup.libraryLookup("Kernel32", Arena.global());
    private static final MemoryLayout STATE = Linker.Option.captureStateLayout();
    private static final long ERROR = STATE.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));
    private static final MethodHandle OPEN = LINKER.downcallHandle(KERNEL.find("CreateFileW").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
    private static final MethodHandle CLOSE = LINKER.downcallHandle(KERNEL.find("CloseHandle").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle NEXT = LINKER.downcallHandle(KERNEL.find("GetFileInformationByHandleEx").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.captureCallState("GetLastError"));

    private static final int FILE_ID_BOTH_DIR_INFO = 10;
    private static final int ERROR_NO_MORE_FILES = 18;
    private static final int BACKUP_SEMANTICS_OPEN_REPARSE_POINT = 0x02200000;
    private static final int REPARSE_POINT = 0x400;
    private static final int DIRECTORY = 0x10;
    private static final int FILE_NAME = 104;

    private NtfsModelDirectory() {}

    /** Hold a directory against rename or deletion across the exclusive link. */
    static java.io.Closeable pin(Path directory) throws IOException {
        var handle = open(directory, 3);
        return () -> release(handle);
    }

    /** NTFS can tunnel creation times across replacements. Compare actual file IDs as well. */
    static String identity(Path path) throws IOException {
        var handle = open(path, 7);
        try (var arena = Arena.ofConfined()) {
            var id = arena.allocate(24, 8);
            var state = arena.allocate(STATE);
            // FileIdInfo contains the volume serial number and the 128-bit file ID.
            if ((int) NEXT.invokeExact(state, handle, 18, id, 24) == 0) {
                throw new IOException("Missing file identity.");
            }
            return java.util.HexFormat.of().formatHex(id.toArray(JAVA_BYTE));
        } catch (Throwable failure) {
            throw new IOException("Cannot identify publication path.", failure);
        } finally {
            release(handle);
        }
    }

    private static MemorySegment open(Path path, int sharing) throws IOException {
        try (var arena = Arena.ofConfined()) {
            var name = arena.allocateFrom(path.toString(), StandardCharsets.UTF_16LE);
            var handle = (MemorySegment) OPEN.invokeExact(name, 0x80, sharing, MemorySegment.NULL, 3,
                    BACKUP_SEMANTICS_OPEN_REPARSE_POINT, MemorySegment.NULL);
            if (handle.address() == -1) {
                throw new IOException("Publication path unavailable.");
            }
            return handle;
        } catch (Throwable failure) {
            throw new IOException("Cannot open publication path.", failure);
        }
    }

    private static void release(MemorySegment handle) throws IOException {
        try {
            if ((int) CLOSE.invokeExact(handle) == 0) {
                throw new IOException("Cannot close publication path.");
            }
        } catch (Throwable failure) {
            throw new IOException("Cannot release publication path.", failure);
        }
    }

    static Map<String, ModelStamp> observe(Path directory) throws IOException {
        var entries = new HashMap<String, ModelStamp>();
        try (var arena = Arena.ofConfined()) {
            var path = arena.allocateFrom(directory.toString(), StandardCharsets.UTF_16LE);
            var buffer = arena.allocate(65536, 8);
            var state = arena.allocate(STATE);
            // FILE_LIST_DIRECTORY, share read/write/delete, OPEN_EXISTING. Never follow a replacement junction.
            var handle = (MemorySegment) OPEN.invokeExact(path, 1, 7, MemorySegment.NULL, 3,
                    BACKUP_SEMANTICS_OPEN_REPARSE_POINT, MemorySegment.NULL);
            if (handle.address() == -1) {
                throw new IOException("Directory unavailable.");
            }
            try {
                int count = 0;
                while ((int) NEXT.invokeExact(state, handle, FILE_ID_BOTH_DIR_INFO, buffer, 65536) != 0) {
                    long pos = 0;
                    while (true) {
                        // FILE_ID_BOTH_DIR_INFO has a variable-length UTF-16 name and 8-byte aligned records.
                        int length = buffer.get(JAVA_INT, pos + 60);
                        int next = buffer.get(JAVA_INT, pos);
                        if (length <= 0 || (length & 1) != 0 || pos + FILE_NAME + length > buffer.byteSize()
                                || next != 0 && (next < FILE_NAME + length || (next & 7) != 0)) {
                            throw new IOException("Invalid directory record.");
                        }
                        String name = new String(buffer.asSlice(pos + FILE_NAME, length).toArray(JAVA_BYTE),
                                StandardCharsets.UTF_16LE);
                        int flags = buffer.get(JAVA_INT, pos + 56);
                        if (!name.equals(".") && !name.equals("..")) {
                            GameObjectInspection.limit(++count <= 8192);
                            if ((flags & DIRECTORY) == 0 && name.endsWith(games.pixscape.runtime.gameobject.GameObjectAsset.EXTENSION)) {
                                if ((flags & REPARSE_POINT) != 0 || buffer.get(JAVA_LONG, pos + 32) == 0) {
                                    throw new IOException("Uncertain directory entry.");
                                }
                                ModelStamp.add(entries, name, new ModelStamp(
                                        buffer.get(JAVA_LONG, pos + 96), buffer.get(JAVA_LONG, pos + 24),
                                        buffer.get(JAVA_LONG, pos + 32), buffer.get(JAVA_LONG, pos + 40), flags));
                            }
                        }
                        if (next == 0) {
                            break;
                        }
                        pos += next;
                    }
                }
                if (state.get(JAVA_INT, ERROR) != ERROR_NO_MORE_FILES) {
                    throw new IOException("Incomplete directory observation.");
                }
            } finally {
                int closed = (int) CLOSE.invokeExact(handle);
                if (closed == 0) {
                    throw new IOException("Cannot close directory.");
                }
            }
        } catch (IOException | RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable unavailable) {
            throw new IOException("Directory observation unavailable.", unavailable);
        }
        return Map.copyOf(entries);
    }
}

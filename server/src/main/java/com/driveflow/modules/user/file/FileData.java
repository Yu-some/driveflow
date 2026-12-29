package com.driveflow.modules.user.file;

/** M01 文件接口的出参与内部视图。 */
public final class FileData {
    private FileData() {}

    public enum Scope { VEHICLE, HANDOVER, LICENSE, SERVICE_REQUEST }

    /** POST /files 的 data，id 为 file_asset 主键的字符串形式。 */
    public record Result(String id) {}

    public record Uploaded(long id, Scope scope, String mimeType, int byteSize) {}

    public record Download(byte[] bytes, String mimeType, String filename, boolean cacheable) {}

    public record Stored(long id, long uploaderId, String storageKey, String mimeType, int byteSize, String scope) {}
}

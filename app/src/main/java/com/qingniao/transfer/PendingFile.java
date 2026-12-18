package com.qingniao.transfer;

/** 待传输列表中的一项。 */
public class PendingFile {
    public final String id;
    public final String uri;
    public final String name;
    public final long size;
    public boolean selected;

    public PendingFile(String id, String uri, String name, long size) {
        this.id = id;
        this.uri = uri;
        this.name = name;
        this.size = size;
    }
}

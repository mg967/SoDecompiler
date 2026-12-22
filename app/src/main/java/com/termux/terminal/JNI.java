package com.termux.terminal;

/**
 * 只借用 Termux 的 PTY 内核（libtermux.so）做真正的伪终端。
 * 包名与类名必须与 .so 里的 JNI 符号 Java_com_termux_terminal_JNI_* 严格一致，不能改。
 * 不含 bootstrap、不依赖 Termux 的 dex 或资源。
 */
public final class JNI {

    static {
        System.loadLibrary("termux");
    }

    /**
     * @return master fd（失败为负数），子进程 pid 通过 processId[0] 回填
     */
    public static native int createSubprocess(String programPath,
                                             String cwd,
                                             String[] args,
                                             String[] env,
                                             int[] processId,
                                             int rows,
                                             int cols);

    public static native void setPtyWindowSize(int fd, int rows, int cols);

    public static native void setPtyUTF8Mode(int fd, boolean utf8Mode);

    public static native int waitFor(int fd);

    public static native void close(int fd);
}

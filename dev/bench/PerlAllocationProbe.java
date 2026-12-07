import java.lang.management.ManagementFactory;

public class PerlAllocationProbe {
    public static void main(String[] args) {
        com.sun.management.ThreadMXBean bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(thread);
        org.perlonjava.app.cli.Main.main(args);
        long allocated = bean.getThreadAllocatedBytes(thread) - before;
        System.out.println("MAIN_THREAD_ALLOCATED_BYTES=" + allocated);
    }
}

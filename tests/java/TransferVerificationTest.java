import java.io.*;
import java.net.InetSocketAddress;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import top.weixiansen574.hybridfilexfer.core.*;
import top.weixiansen574.hybridfilexfer.core.bean.*;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkTransferFileAccess;
import top.weixiansen574.nio.DataByteChannel;

/** 传输后双端 SHA-256 校验、不一致分批重传修复与软停止回归测试。 */
public final class TransferVerificationTest {
    private static int checks;
    private static final int MB=1024*1024;
    private static void check(boolean value,String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
    private static TransferOptions options(boolean sha) {
        TransferOptions o=new TransferOptions(); o.verifySha256=sha;
        o.conflictPolicy=TransferOptions.ConflictPolicy.OVERWRITE; o.timeoutSeconds=5;
        return o;
    }
    private static final class Pair implements AutoCloseable {
        final SocketChannel left,right;
        Pair() throws IOException {
            try (ServerSocketChannel listener=ServerSocketChannel.open()) {
                listener.bind(new InetSocketAddress("127.0.0.1",0));
                left=SocketChannel.open(listener.getLocalAddress()); right=listener.accept();
                left.socket().setTcpNoDelay(true); right.socket().setTcpNoDelay(true);
            }
        }
        public void close() throws IOException { left.close(); right.close(); }
    }
    private static final class Observer implements TransferFileCallback {
        volatile ReliableTransfer transfer;
        volatile TransferSummary summary;
        volatile VerificationProgress verification;
        volatile Consumer<VerificationProgress> verificationHook;
        volatile Runnable taskHook;
        final List<String> messages=new CopyOnWriteArrayList<>();
        final Set<String> phases=ConcurrentHashMap.newKeySet();
        volatile int complete,incomplete,stopped,channelErrors;
        public void onVerificationProgress(VerificationProgress p) {
            verification=p; phases.add(p.phase);
            if (verificationHook!=null) verificationHook.accept(p);
        }
        public void onChannelTask(String n,String p,boolean u,long o,long l,long s) { if (taskHook!=null) taskHook.run(); }
        public void onSummary(TransferSummary s) { summary=s; }
        public void onFileResult(String p,String status,String m) { messages.add(status+":"+m); }
        public void onFileUploading(String i,String p,long n,long t) {}
        public void onFileDownloading(String i,String p,long n,long t) {}
        public void onSpeedInfo(List<TrafficInfo> t) {}
        public void onChannelComplete(String i,long n,long t) {}
        public void onChannelError(String i,int t,String m) { channelErrors++; }
        public void onReadFileError(String m) {}
        public void onWriteFileError(String m) {}
        public void onComplete(boolean u,long n,long t) { complete++; }
        public void onVerificationStopped(boolean u,long n,long t) { stopped++; }
        public void onIncomplete() { incomplete++; }
    }
    /** 在保持真实文件读写句柄的基础上人为延迟哈希读取，用于测试校验阶段的软停止时机。 */
    private static final class SlowRead extends FileChannel {
        final FileChannel delegate;
        final int delay;
        final Runnable beforeRead;
        SlowRead(FileChannel delegate,int delay,Runnable beforeRead) {
            this.delegate=delegate; this.delay=delay; this.beforeRead=beforeRead;
        }
        public int read(ByteBuffer b,long p) throws IOException {
            if (beforeRead!=null) beforeRead.run();
            try { if (delay>0) Thread.sleep(delay); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Synthetic hash interrupted",e); }
            return delegate.read(b,p);
        }
        public int read(ByteBuffer b) throws IOException { return delegate.read(b); }
        public long read(ByteBuffer[] b,int o,int l) throws IOException { return delegate.read(b,o,l); }
        public int write(ByteBuffer b) throws IOException { return delegate.write(b); }
        public int write(ByteBuffer b,long p) throws IOException { return delegate.write(b,p); }
        public long write(ByteBuffer[] b,int o,int l) throws IOException { return delegate.write(b,o,l); }
        public long position() throws IOException { return delegate.position(); }
        public FileChannel position(long p) throws IOException { delegate.position(p); return this; }
        public long size() throws IOException { return delegate.size(); }
        public FileChannel truncate(long n) throws IOException { delegate.truncate(n); return this; }
        public void force(boolean m) throws IOException { delegate.force(m); }
        public long transferTo(long p,long n,WritableByteChannel c) throws IOException { return delegate.transferTo(p,n,c); }
        public long transferFrom(ReadableByteChannel c,long p,long n) throws IOException { return delegate.transferFrom(c,p,n); }
        public MappedByteBuffer map(MapMode m,long p,long n) throws IOException { return delegate.map(m,p,n); }
        public FileLock lock(long p,long n,boolean s) throws IOException { return delegate.lock(p,n,s); }
        public FileLock tryLock(long p,long n,boolean s) throws IOException { return delegate.tryLock(p,n,s); }
        protected void implCloseChannel() throws IOException { delegate.close(); }
    }
    private static final class AuditFs extends JdkTransferFileAccess {
        final AtomicInteger sealed,openHashes=new AtomicInteger(),maxHashes=new AtomicInteger(),hashes=new AtomicInteger();
        final Set<String> reserved=ConcurrentHashMap.newKeySet();
        final Map<String,Integer> generations=new ConcurrentHashMap<>();
        final Map<String,String> paths=new ConcurrentHashMap<>();
        final AtomicInteger maxReserved=new AtomicInteger(),resets=new AtomicInteger(),checkpoints=new AtomicInteger();
        volatile int expectedSealed,delay,corruptGenerations;
        volatile boolean earlyHash,earlyRetry,hashIo;
        volatile Runnable hashHook;
        volatile Runnable beforeHashOpen;
        volatile int slowOpenMillis;
        volatile IntSupplier comparisons;
        AuditFs(AtomicInteger sealed) { this.sealed=sealed; }
        private Handle monitored(Handle handle) {
            if (sealed.get()<expectedSealed) earlyHash=true;
            hashes.incrementAndGet(); maxHashes.accumulateAndGet(openHashes.incrementAndGet(),Math::max);
            AtomicBoolean closed=new AtomicBoolean();
            return new Handle(new SlowRead(handle.channel,delay,hashHook),()-> {
                if (closed.compareAndSet(false,true)) {
                    try { handle.close(); } finally { openHashes.decrementAndGet(); }
                }
            });
        }
        @Override public Handle openRead(String path) throws IOException {
            if (Thread.currentThread().getName().equals("HFX-SHA256") && slowOpenMillis>0) {
                if (beforeHashOpen!=null) beforeHashOpen.run();
                long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(slowOpenMillis);
                // 模拟底层文件系统打开操作延迟返回句柄的场景。
                while (System.nanoTime()<until) {
                    try { Thread.sleep(10); } catch (InterruptedException ignored) { }
                }
            }
            Handle h=super.openRead(path);
            return Thread.currentThread().getName().equals("HFX-SHA256")?monitored(h):h;
        }
        @Override public synchronized Prepared prepare(String root,String relative,String identity,long size,long modified,String hash,TransferOptions o) throws IOException {
            Prepared p=super.prepare(root,relative,identity,size,modified,hash,o);
            paths.put(p.token,relative); return p;
        }
        @Override public synchronized void checkpoint(String token,long offset) throws IOException {
            super.checkpoint(token,offset); if (offset>0) checkpoints.incrementAndGet();
        }
        @Override public synchronized void seal(String token) throws IOException {
            int generation=generations.merge(token,1,Integer::sum);
            if (paths.get(token).equals("repair.bin") && generation<=corruptGenerations) {
                try (RandomAccessFile f=new RandomAccessFile(stagingPath(token),"rw")) {
                    int value=f.read(); f.seek(0); f.write(value^0x40);
                }
            }
            super.seal(token); sealed.incrementAndGet();
        }
        @Override public synchronized Handle openSealedRead(String token) throws IOException {
            if (hashIo && paths.get(token).equals("repair.bin")) throw new IOException("Synthetic verification permission denied");
            Handle handle=super.openSealedRead(token);
            reserved.add(token); maxReserved.accumulateAndGet(reserved.size(),Math::max);
            return monitored(handle);
        }
        @Override public synchronized void releaseVerification(String token) throws IOException {
            super.releaseVerification(token); reserved.remove(token);
        }
        @Override public synchronized void completeVerification(String token,String expected,String actual) throws IOException {
            super.completeVerification(token,expected,actual); reserved.remove(token);
        }
        @Override public synchronized void resetForRetry(String token) throws IOException {
            if (resets.get()==0 && comparisons!=null && comparisons.getAsInt()<expectedSealed) earlyRetry=true;
            super.resetForRetry(token); resets.incrementAndGet();
        }
        @Override public synchronized void endSession() throws IOException { try { super.endSession(); } finally { reserved.clear(); } }
    }
    private static final class Fixture implements AutoCloseable {
        final Path source=Files.createTempDirectory("hfx401-source-"),target=Files.createTempDirectory("hfx401-target-");
        final AtomicInteger sealed=new AtomicInteger();
        final AuditFs sourceFs=new AuditFs(sealed),targetFs=new AuditFs(sealed);
        final Observer send=new Observer(),receive=new Observer();
        final List<String> names=new ArrayList<>();
        final List<Pair> pairs=new ArrayList<>();
        final List<DataByteChannel> senderChannels=new ArrayList<>(),receiverChannels=new ArrayList<>();
        final ExecutorService executor=Executors.newFixedThreadPool(2);
        DataByteChannel senderControl,receiverControl;
        Function<ByteChannel,ByteChannel> dataWrapper=c->c;
        boolean sent,received;
        Fixture() throws IOException {}
        void file(String name,int size) throws IOException {
            byte[] bytes=new byte[size]; new Random(names.size()+200).nextBytes(bytes);
            Files.write(source.resolve(name),bytes); names.add(name);
        }
        void run(TransferOptions proposed,TransferOptions configured,int channels) throws Exception {
            Pair control=new Pair(); pairs.add(control);
            senderControl=new DataByteChannel(control.left); receiverControl=new DataByteChannel(control.right);
            List<TransferConnection> a=new ArrayList<>(),b=new ArrayList<>();
            for (int i=0;i<channels;i++) {
                Pair p=new Pair(); pairs.add(p);
                DataByteChannel left=new DataByteChannel(i==0?dataWrapper.apply(p.left):p.left),right=new DataByteChannel(p.right);
                senderChannels.add(left); receiverChannels.add(right);
                a.add(new TransferConnection("synthetic-"+i,left)); b.add(new TransferConnection("synthetic-"+i,right));
            }
            send.transfer=new ReliableTransfer(sourceFs,senderControl,a,new LinkedBlockingDeque<>(),send);
            receive.transfer=new ReliableTransfer(targetFs,receiverControl,b,new LinkedBlockingDeque<>(),receive);
            List<RemoteFile> files=new ArrayList<>(); for (String n:names) files.add(new RemoteFile(source.resolve(n).toFile()));
            Future<Boolean> r=executor.submit(()->receive.transfer.receive(configured,true));
            Future<Boolean> s=executor.submit(()->send.transfer.send(files,new Directory(source.toString(),Directory.getCurrentFileSystem()),
                    new Directory(target.toString(),Directory.getCurrentFileSystem()),proposed));
            sent=s.get(25,TimeUnit.SECONDS); received=r.get(25,TimeUnit.SECONDS);
        }
        void reusable() throws Exception {
            check(sent && received,"Clean protocol boundary was not completed");
            Future<?> probe=executor.submit(()-> {
                try {
                    senderControl.writeInt(0x1234); check(receiverControl.readInt()==0x1234,"Trailing control frame");
                    receiverControl.writeInt(0x5678); check(senderControl.readInt()==0x5678,"Trailing reverse control frame");
                    for (int i=0;i<senderChannels.size();i++) {
                        senderChannels.get(i).writeInt(0x1234); check(receiverChannels.get(i).readInt()==0x1234,"Trailing data frame");
                        receiverChannels.get(i).writeInt(0x5678); check(senderChannels.get(i).readInt()==0x5678,"Trailing reverse data frame");
                    }
                } catch (IOException e) { throw new RuntimeException(e); }
            });
            probe.get(3,TimeUnit.SECONDS);
            check(sourceFs.openHashes.get()==0 && targetFs.openHashes.get()==0 && targetFs.reserved.isEmpty(),"Hash handle or reservation leaked");
            check(Thread.getAllStackTraces().keySet().stream().noneMatch(t->t.isAlive() && t.getName().equals("HFX-SHA256")),"Hash worker survived completion");
        }
        void equal(String name,String destination) throws IOException {
            check(Arrays.equals(Files.readAllBytes(source.resolve(name)),Files.readAllBytes(target.resolve(destination))),"Received bytes differ");
        }
        void anotherTransfer() throws Exception {
            String name="next-session.bin"; file(name,2048);
            Observer nextSend=new Observer(),nextReceive=new Observer();
            List<TransferConnection> a=new ArrayList<>(),b=new ArrayList<>();
            for (int i=0;i<senderChannels.size();i++) {
                a.add(new TransferConnection("reused-"+i,senderChannels.get(i)));
                b.add(new TransferConnection("reused-"+i,receiverChannels.get(i)));
            }
            ReliableTransfer sender=new ReliableTransfer(sourceFs,senderControl,a,new LinkedBlockingDeque<>(),nextSend);
            ReliableTransfer receiver=new ReliableTransfer(targetFs,receiverControl,b,new LinkedBlockingDeque<>(),nextReceive);
            Future<Boolean> r=executor.submit(()->receiver.receive(options(false),true));
            Future<Boolean> s=executor.submit(()->sender.send(Collections.singletonList(new RemoteFile(source.resolve(name).toFile())),
                    new Directory(source.toString(),Directory.getCurrentFileSystem()),
                    new Directory(target.toString(),Directory.getCurrentFileSystem()),options(false)));
            check(s.get(10,TimeUnit.SECONDS) && r.get(10,TimeUnit.SECONDS),"Next transfer could not reuse the stopped connection");
            check(nextSend.summary.isSuccessful() && nextReceive.summary.completedFiles==1,"Next transfer inherited verification stop state");
            equal(name,name);
        }
        public void close() throws Exception {
            if (send.transfer!=null) send.transfer.cancel(); if (receive.transfer!=null) receive.transfer.cancel();
            for (Pair p:pairs) p.close();
            executor.shutdownNow(); executor.awaitTermination(5,TimeUnit.SECONDS);
            sourceFs.endSession(); targetFs.endSession();
            for (Path root:Arrays.asList(source,target)) try (java.util.stream.Stream<Path> walk=Files.walk(root)) {
                for (Path p:(Iterable<Path>)walk.sorted(Comparator.reverseOrder())::iterator) Files.deleteIfExists(p);
            }
        }
    }
    /** 按字节流解析发送帧并按指定条件注入数据损坏，以测试 CRC32 与 SHA-256 错误恢复。 */
    private static final class CorruptOneBlock implements ByteChannel {
        final ByteChannel delegate;
        final ByteBuffer header=ByteBuffer.allocate(24);
        int payload,blocks;
        boolean changed;
        CorruptOneBlock(ByteChannel delegate) { this.delegate=delegate; }
        public int write(ByteBuffer bytes) throws IOException {
            int start=bytes.position(),limit=bytes.limit(),flip=-1;
            // 独立跟踪帧头与载荷边界，兼容拆包写入。
            if (payload==0) {
                int wanted=header.position()<4?4-header.position():(header.getInt(0)==10?24:8)-header.position();
                bytes.limit(start+Math.min(bytes.remaining(),wanted));
            } else {
                bytes.limit(start+Math.min(bytes.remaining(),payload));
                if (!changed) { flip=start; bytes.put(flip,(byte)(bytes.get(flip)^1)); }
            }
            int n;
            try { n=delegate.write(bytes); }
            finally { if (flip>=0) bytes.put(flip,(byte)(bytes.get(flip)^1)); bytes.limit(limit); }
            if (payload>0) { payload-=n; if (flip>=0 && n>0) changed=true; }
            else {
                ByteBuffer copied=bytes.duplicate(); copied.position(start); copied.limit(start+n); header.put(copied);
                if (header.position()>=4) {
                    int command=header.getInt(0),length=command==10?24:8;
                    if (header.position()==length) {
                        if (command==10) { payload=header.getInt(16); blocks++; }
                        else if (command!=11) throw new IOException("Unexpected synthetic frame");
                        header.clear();
                    }
                }
            }
            return n;
        }
        public int read(ByteBuffer b) throws IOException { return delegate.read(b); }
        public boolean isOpen() { return delegate.isOpen(); }
        public void close() throws IOException { delegate.close(); }
    }
    private static void defaultAndCrc() throws Exception {
        check(!new TransferOptions().verifySha256,"Full SHA should be opt-in");
        try (Fixture f=new Fixture()) {
            f.file("crc.bin",4096); AtomicReference<CorruptOneBlock> corrupt=new AtomicReference<>();
            f.dataWrapper=c->{ CorruptOneBlock v=new CorruptOneBlock(c); corrupt.set(v); return v; };
            f.run(options(false),options(false),1);
            check(corrupt.get().changed && corrupt.get().blocks==2,"CRC corruption did not retry exactly the damaged block: frames="+corrupt.get().blocks+", changed="+corrupt.get().changed+", errors="+f.send.summary.failures);
            check(f.targetFs.checkpoints.get()==1,"CRC-invalid bytes reached the durable checkpoint");
            check(f.send.channelErrors==0 && f.receive.channelErrors==0,"CRC mismatch retired a healthy channel");
            check(!f.send.summary.verificationEnabled && f.send.summary.verifiedFiles==0 && f.send.summary.unverifiedFiles==0
                    && f.send.summary.isSuccessful() && f.sourceFs.hashes.get()==0,"Default transfer incorrectly hashed or reported unverified");
            f.equal("crc.bin","crc.bin"); f.reusable();
        }
    }
    private static void crcBufferViews() throws Exception {
        java.lang.reflect.Method checksum=ReliableTransfer.class.getDeclaredMethod("crc32",ByteBuffer.class);
        checksum.setAccessible(true);
        byte[] bytes=new byte[32]; new Random(401).nextBytes(bytes);
        ByteBuffer heap=ByteBuffer.wrap(bytes),direct=ByteBuffer.allocateDirect(bytes.length);
        direct.put(bytes); direct.flip();
        heap.position(3); heap.limit(23); direct.position(3); direct.limit(23);
        ByteBuffer heapSlice=heap.slice(),directSlice=direct.slice();
        List<ByteBuffer> views=Arrays.asList(heapSlice,heapSlice.asReadOnlyBuffer(),directSlice,directSlice.asReadOnlyBuffer());
        java.util.zip.CRC32 expected=new java.util.zip.CRC32(); expected.update(bytes,7,13);
        for (ByteBuffer view:views) {
            view.position(4); view.limit(17); view.mark();
            check(((Integer)checksum.invoke(null,view)).intValue()==(int)expected.getValue(),"CRC did not respect buffer slice boundaries");
            check(view.position()==4 && view.limit()==17,"CRC changed the caller's position or limit");
            view.reset(); check(view.position()==4,"CRC invalidated the caller's mark");
            view.position(17);
            check(((Integer)checksum.invoke(null,view)).intValue()==0,"CRC of an empty view was not zero");
        }
    }
    private static void deferredAndBounded(boolean slowSource) throws Exception {
        try (Fixture f=new Fixture()) {
            for (int i=0;i<11;i++) f.file("batch-"+i+".bin",128*1024);
            f.file("empty.bin",0);
            f.sourceFs.expectedSealed=f.targetFs.expectedSealed=12;
            f.sourceFs.delay=slowSource?90:2; f.targetFs.delay=slowSource?2:90;
            AuditFs slower=slowSource?f.sourceFs:f.targetFs;
            Observer faster=slowSource?f.receive:f.send;
            slower.hashHook=()-> {
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while (!faster.phases.contains("waiting-peer") && System.nanoTime()<until) {
                    try { Thread.sleep(1); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                }
            };
            f.run(options(true),options(true),2);
            check(!f.sourceFs.earlyHash && !f.targetFs.earlyHash,"Complete SHA started before all initial files arrived");
            check(f.sourceFs.maxHashes.get()==2 && f.targetFs.maxHashes.get()==2,"Two-file parallel hashing was not exercised");
            check(f.targetFs.maxReserved.get()<=8 && f.targetFs.maxReserved.get()>=2,"Verification waiting window exceeded eight or did not overlap");
            if (slowSource) check(f.targetFs.maxReserved.get()==8,"Fast receiver did not exercise the full bounded pending window: "+f.targetFs.maxReserved.get());
            check((slowSource?f.receive:f.send).phases.contains("waiting-peer"),"Faster endpoint did not wait for its peer");
            check(f.send.summary.verifiedFiles==12 && f.receive.summary.verifiedFiles==12 && f.send.summary.verificationRounds==1,"Deferred batch did not all verify");
            for (String name:f.names) f.equal(name,name);
            f.reusable();
        }
    }
    private static void repairRounds() throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("repair.bin",2*MB+17); f.file("healthy.bin",128*1024);
            byte[] original={4,3,2,1}; Files.write(f.target.resolve("repair.bin"),original);
            f.targetFs.corruptGenerations=2; f.targetFs.expectedSealed=2;
            f.targetFs.comparisons=()->f.receive.verification==null?0:(int)f.receive.verification.checkedFiles;
            TransferOptions o=options(true); o.conflictPolicy=TransferOptions.ConflictPolicy.KEEP_BOTH;
            f.run(o,o,2);
            check(f.send.summary.verifiedFiles==2 && f.send.summary.verificationRounds==3 && f.send.summary.retriedFiles==1,"Repeated repair rounds or distinct-file counts are wrong");
            // 后续修复轮次仅统计本轮重传的文件。
            check(f.targetFs.resets.get()==2,"Only checksum mismatches should be retried");
            check(!f.targetFs.earlyRetry,"Repair started before the entire verification round completed");
            check(f.send.summary.transferredBytes==3L*(2*MB+17)+128*1024,"Healthy file was retransmitted with mismatches");
            check(Arrays.equals(original,Files.readAllBytes(f.target.resolve("repair.bin"))),"Keep-both replaced the original");
            check(!Files.exists(f.target.resolve("repair (2).bin")),"Retry changed the fixed keep-both target");
            f.equal("repair.bin","repair (1).bin"); f.equal("healthy.bin","healthy.bin"); f.reusable();
        }
    }
    private static void stopHash(boolean sender,boolean waitPeer) throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("pending.bin",256*1024); Files.write(f.target.resolve("pending.bin"),new byte[]{7});
            Observer stop=sender?f.send:f.receive;
            AuditFs stopFs=sender?f.sourceFs:f.targetFs,peerFs=sender?f.targetFs:f.sourceFs;
            if (waitPeer) {
                peerFs.delay=200;
                stop.verificationHook=p->{ if (p.phase.equals("waiting-peer")) stop.transfer.stopVerification(); };
            } else {
                stopFs.delay=100;
                stopFs.hashHook=()->stop.transfer.stopVerification();
            }
            f.run(options(true),options(true),1);
            check(f.send.summary.verificationStopped && f.receive.summary.verificationStopped,"Soft stop was not synchronized");
            check(f.send.summary.unverifiedFiles==1 && f.receive.summary.unverifiedFiles==1 && !f.send.summary.isSuccessful(),"Unchecked file was counted as successful");
            check(stop.stopped==1 && f.send.complete==0 && f.receive.complete==0,"Incorrect stopped callback");
            check(Arrays.equals(Files.readAllBytes(f.target.resolve("pending.bin")),new byte[]{7}),"Stopped verification overwrote original");
            f.equal("pending.bin","pending (unverified 1).bin"); f.reusable();
            if (sender && !waitPeer) f.anotherTransfer();
        }
    }
    private static void stopRetry(boolean sender) throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("repair.bin",3*MB+9); byte[] original={8,6}; Files.write(f.target.resolve("repair.bin"),original);
            f.targetFs.corruptGenerations=1;
            Observer stop=sender?f.send:f.receive;
            stop.taskHook=()-> {
                if (stop.verification!=null && stop.verification.phase.equals("retrying")) stop.transfer.stopVerification();
            };
            f.run(options(true),options(true),1);
            check(f.targetFs.resets.get()==1 && f.send.summary.retriedFiles==1,"Stop did not exercise active repair data");
            check(f.send.summary.verificationStopped && f.receive.summary.verificationStopped && f.send.summary.verificationFailedFiles==1,"Known mismatch was lost during repair stop");
            check(f.send.messages.stream().noneMatch(s->s.contains("Unknown") || s.contains("expired"))
                    && f.receive.summary.failures.stream().noneMatch(s->s.contains("Unknown") || s.contains("expired")),"Repeated token cleanup replaced the mismatch cause");
            check(Arrays.equals(original,Files.readAllBytes(f.target.resolve("repair.bin"))),"Stopped partial retry damaged original");
            try (java.util.stream.Stream<Path> paths=Files.list(f.target)) {
                check(paths.filter(p->!p.getFileName().toString().startsWith(".hfx-")).count()==1,"Incomplete retry was published");
            }
            f.reusable();
        }
    }
    private static void ioFailureAndSourceChange(boolean sourceChange) throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("repair.bin",128*1024); f.file("healthy.bin",128*1024);
            if (sourceChange) {
                AtomicBoolean changed=new AtomicBoolean();
                f.send.verificationHook=p->{
                    if (changed.compareAndSet(false,true)) {
                        try { Files.write(f.source.resolve("repair.bin"),new byte[]{1,2,3}); }
                        catch (IOException e) { throw new RuntimeException(e); }
                    }
                };
            } else f.targetFs.hashIo=true;
            f.run(options(true),options(true),1);
            check(f.send.summary.verificationFailedFiles==1 && f.receive.summary.verifiedFiles==1,"Hash IO/source-change failure was not isolated");
            check(f.targetFs.resets.get()==0 && f.send.summary.retriedFiles==0,"IO/source change was treated as a checksum mismatch");
            check(!Files.exists(f.target.resolve("repair.bin")),"Failed verification published data");
            f.equal("healthy.bin","healthy.bin"); f.reusable();
        }
    }
    private static void boundedFailureSummary() throws Exception {
        try (Fixture f = new Fixture()) {
            // 把长路径放在第一条，确保路径与异常消息拼接后的整条明细也受到长度限制。
            String segment = String.join("", Collections.nCopies(180, "x"));
            String missing = String.join("/", Collections.nCopies(4, segment));
            f.names.add(missing);
            for (int i = 0; i < 100; i++) f.names.add("missing-" + i);
            f.file("repair.bin", 1024);
            f.targetFs.hashIo = true;
            f.run(options(true), options(true), 1);
            for (TransferSummary summary : Arrays.asList(f.send.summary, f.receive.summary)) {
                check(summary.failedFiles == 102 && summary.verificationFailedFiles == 1 && !summary.isSuccessful(),
                        "The total must include all 101 transfer failures and the final hash failure");
                check(summary.failures.size() == 100, "The two failure paths must share one bounded list");
                check(summary.failures.get(0).length() == 1024
                                && summary.failures.get(0).startsWith(f.source.resolve(missing).toString()),
                        "The first failure must retain the truncated path and message");
                check(summary.failures.get(98).contains("missing-97")
                                && summary.failures.get(99).contains("omitted"),
                        "Overflow must preserve the earlier details and mark the omission");
            }
            f.reusable();
        }
    }
    private static void oneSidedSha(boolean sender) throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("selected.bin",1024); f.run(options(sender),options(!sender),1);
            check(f.send.summary.verificationEnabled && f.receive.summary.verificationEnabled
                    && f.send.summary.verifiedFiles==1 && f.receive.summary.verifiedFiles==1,"One endpoint's requested SHA was silently disabled");
            f.reusable();
        }
    }
    private static void stopThenDisconnect() throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("cancelled.bin",MB);
            AtomicBoolean once=new AtomicBoolean();
            f.send.verificationHook=p->{ if (once.compareAndSet(false,true)) { f.send.transfer.stopVerification(); f.send.transfer.cancel(); } };
            f.run(options(true),options(true),1);
            check(!f.sent && !f.received && f.send.stopped==0 && f.send.incomplete==1 && f.receive.stopped==0,
                    "Hard cancellation after soft stop claimed a reusable connection");
            check(f.send.summary.cancelled,"Hard cancellation flag was lost");
        }
    }
    private static void uninterruptibleHashOpenFailsConnection() throws Exception {
        try (Fixture f=new Fixture()) {
            f.file("slow-provider.bin",1024);
            f.sourceFs.slowOpenMillis=5700;
            f.sourceFs.beforeHashOpen=()->f.send.transfer.stopVerification();
            f.run(options(true),options(true),1);
            check(!f.sent && !f.received && f.send.stopped==0 && f.send.incomplete==1,
                    "Unstoppable hash provider was reported as a clean reusable stop");
            check(f.send.summary.failures.stream().anyMatch(s->s.contains("workers did not stop")),
                    "Worker termination failure was not explained");
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime()<until && Thread.getAllStackTraces().keySet().stream().anyMatch(t->t.isAlive() && t.getName().equals("HFX-SHA256")))
                Thread.sleep(10);
            check(f.sourceFs.openHashes.get()==0 && Thread.getAllStackTraces().keySet().stream().noneMatch(t->t.isAlive() && t.getName().equals("HFX-SHA256")),
                    "A handle returned after shutdown was leaked");
        }
    }
    public static void main(String[] args) throws Exception {
        crcBufferViews();
        defaultAndCrc();
        deferredAndBounded(false); deferredAndBounded(true);
        repairRounds();
        stopHash(true,false); stopHash(false,false); stopHash(true,true); stopHash(false,true);
        stopRetry(true); stopRetry(false);
        ioFailureAndSourceChange(false); ioFailureAndSourceChange(true);
        boundedFailureSummary();
        oneSidedSha(true); oneSidedSha(false);
        stopThenDisconnect();
        uninterruptibleHashOpenFailsConnection();
        System.out.println("TransferVerificationTest: "+checks+" checks passed");
    }
}

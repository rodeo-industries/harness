(ns sandbox-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cordis :as cordis]
            [cordis.resources :as resources]
            [harness-test :as h]
            [tool-test :as tool])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream File IOException InputStream OutputStream PrintStream StringWriter]
           [java.lang ProcessBuilder ProcessHandle]
           [java.net InetAddress ServerSocket StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels ServerSocketChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file AccessDeniedException FileSystemException Files LinkOption Path]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.sql Connection DriverManager]
           [java.util Locale UUID]
           [java.util.concurrent CountDownLatch TimeUnit]))

(def ^:private sandbox-dir (io/file h/plugins "llm" "sandbox"))
(def ^:private common-file (io/file sandbox-dir "common.clj"))
(def ^:private core-file (io/file sandbox-dir "core.clj"))
(def ^:private macos-file (io/file sandbox-dir "macos.clj"))
(def ^:private win32-file (io/file sandbox-dir "win32.clj"))
(def ^:private sandbox-plugin-file (io/file h/plugins "llm" "sandbox.clj"))

(defn- load-anonymous-module [^File file]
  (let [space (create-ns (gensym "cordis.sandbox.test-load"))]
    (try
      (binding [*ns* space
                *file* (.getAbsolutePath file)]
        (refer 'clojure.core)
        (with-open [reader (Files/newBufferedReader (.toPath file) StandardCharsets/UTF_8)]
          (clojure.lang.Compiler/load reader (.getAbsolutePath file) (.getName file))))
      (catch Throwable cause
        (remove-ns (ns-name space))
        (throw cause)))))

(defn- with-anonymous-module
  "Load a Clojure file into a fresh gensym namespace with *warn-on-reflection* enabled,
  pass {:module mod :warnings str} to f, and remove the gensym namespace cleanly in finally."
  [^File file f]
  (let [space (create-ns (gensym "cordis.sandbox.test-load"))
        err-writer (StringWriter.)]
    (try
      (let [mod (binding [*ns* space
                          *file* (.getAbsolutePath file)
                          *warn-on-reflection* true
                          *err* err-writer]
                  (refer 'clojure.core)
                  (with-open [reader (Files/newBufferedReader (.toPath file) StandardCharsets/UTF_8)]
                    (clojure.lang.Compiler/load reader (.getAbsolutePath file) (.getName file))))]
        (f {:module mod :warnings (str err-writer)}))
      (finally
        (remove-ns (ns-name space))))))

(def ^:private core-mod (delay (load-anonymous-module core-file)))

(defn- macos? []
  (= :macos ((:platform @core-mod))))

(defn- windows-os? []
  (= :windows ((:platform @core-mod))))

(defn- posix-fs? [^File f]
  (contains? (.supportedFileAttributeViews (.getFileSystem (.toPath f))) "posix"))

(defn- try-create-symlink!
  "Create a true symbolic link from `link` to `target` via Files/createSymbolicLink.
  Returns false on OS privilege/unsupported errors (e.g. non-elevated Windows without
  Developer Mode or SeCreateSymbolicLinkPrivilege) without falling back to junctions."
  [^File link ^File target]
  (try
    (Files/createSymbolicLink (.toPath link) (.toPath target) (make-array FileAttribute 0))
    true
    (catch Exception e
      (if (or (instance? FileSystemException e)
              (instance? AccessDeniedException e)
              (instance? UnsupportedOperationException e))
        false
        (throw e)))))

(defn- try-create-dir-link!
  "Create a directory link from `link` to `target`, trying a true symbolic link first
  and falling back on Windows to an NTFS junction (`mklink /J`) for junction-aware
  cleanup tests."
  [^File link ^File target]
  (or (try-create-symlink! link target)
      (if (and (windows-os?) (.isDirectory target))
        (try
          (let [pb (ProcessBuilder. ^java.util.List
                                    ["cmd.exe" "/d" "/c" "mklink" "/J"
                                     (.getAbsolutePath link) (.getAbsolutePath target)])
                _ (.redirectErrorStream pb true)
                p (.start pb)
                _ (slurp (.getInputStream p))
                exited? (.waitFor p 5 TimeUnit/SECONDS)]
            (boolean (and exited?
                          (zero? (.exitValue p))
                          (Files/exists (.toPath link)
                                        (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))))
          (catch Exception _ false))
        false)))

(defn- python-cmd []
  (let [{:keys [register-plugin! entrypoint-value]} (cordis/application {:plugin-path h/plugin-path})]
    (try
      (register-plugin! "cordis/plugins/runtimes/command")
      (register-plugin! "cordis/plugins/python-env")
      (vec ((entrypoint-value :runtime/python)))
      (catch Exception _
        ["/usr/bin/python3" "-I" "-B"]))))

(defn- run-sandboxed!
  "Spawn a command through sandbox/core.clj, capture stdout/stderr, wait up to timeout-ms,
  and close! cleanly in finally."
  ([spec] (run-sandboxed! spec 15000))
  ([spec timeout-ms]
   (let [proc ((:spawn! @core-mod) spec)]
     (try
       (let [out-fut (future (slurp (:stdout proc) :encoding "UTF-8"))
             err-fut (when (:stderr proc) (future (slurp (:stderr proc) :encoding "UTF-8")))
             exited? ((:wait-for proc) timeout-ms)]
         (when-not exited?
           ((:destroy! proc))
           ((:wait-for proc) 2000))
         {:exited? exited?
          :exit-code ((:exit-code proc))
          :stdout (deref out-fut 5000 "")
          :stderr (if err-fut (deref err-fut 5000 "") "")
          :work-dir (:work-dir proc)})
       (finally
         ((:close! proc)))))))

(defn- wait-for-file! [^File f timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (cond
        (.isFile f) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 25) (recur))))))

(defn- wait-pid-gone! [^long pid timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [handle (ProcessHandle/of pid)]
        (cond
          (not (.isPresent handle)) true
          (not (.isAlive ^ProcessHandle (.get handle))) true
          (>= (System/currentTimeMillis) deadline) false
          :else (do (Thread/sleep 25) (recur)))))))

(defn- set-posix-mode! [^File f ^String mode]
  (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString mode)))

;; ---- 1. Filesystem isolation, locking on :read-literals, W^X, & stdio modes (live macOS Seatbelt) ----

(deftest seatbelt-filesystem-isolation
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools")
              allowed-file (io/file dir "allowed.txt")
              sibling-secret (io/file dir "sibling-secret.txt")
              uploads-root (io/file dir "uploads")
              thread1-dir (io/file uploads-root "1")
              thread2-dir (io/file uploads-root "2")
              thread1-doc (io/file thread1-dir "doc-1.txt")
              thread2-doc (io/file thread2-dir "doc-2.txt")
              lock-literal (io/file uploads-root ".edit.lock")
              explicit-rw-dir (io/file dir "writable")
              user-home (System/getProperty "user.home")
              ssh-dir (io/file user-home ".ssh")
              ssh-probe (or (first (filter #(.isFile ^File %) (or (.listFiles ssh-dir) [])))
                            ssh-dir)
              probe-py (str "import errno, fcntl, json, os, sys\n"
                            "def try_read(p):\n"
                            "    try:\n"
                            "        if os.path.isdir(p):\n"
                            "            os.listdir(p)\n"
                            "            return 'ok'\n"
                            "        with open(p, 'r', encoding='utf-8') as f:\n"
                            "            return 'ok:' + f.read()\n"
                            "    except PermissionError as e:\n"
                            "        return f'denied:{e.errno}'\n"
                            "    except FileNotFoundError:\n"
                            "        return 'missing'\n"
                            "    except OSError as e:\n"
                            "        return f'oserror:{e.errno}'\n"
                            "def try_write(p, content):\n"
                            "    try:\n"
                            "        with open(p, 'w', encoding='utf-8') as f:\n"
                            "            f.write(content)\n"
                            "        return 'ok'\n"
                            "    except PermissionError as e:\n"
                            "        return f'denied:{e.errno}'\n"
                            "    except OSError as e:\n"
                            "        return f'oserror:{e.errno}'\n"
                            "def try_dir_flock(p):\n"
                            "    try:\n"
                            "        fd = os.open(p, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)\n"
                            "        try:\n"
                            "            fcntl.flock(fd, fcntl.LOCK_SH)\n"
                            "            fcntl.flock(fd, fcntl.LOCK_UN)\n"
                            "            return 'ok'\n"
                            "        finally:\n"
                            "            os.close(fd)\n"
                            "    except PermissionError as e:\n"
                            "        return f'denied:{e.errno}'\n"
                            "    except OSError as e:\n"
                            "        return f'oserror:{e.errno}'\n"
                            "def try_file_lockf(p):\n"
                            "    try:\n"
                            "        fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)\n"
                            "        try:\n"
                            "            fcntl.lockf(fd, fcntl.LOCK_SH)\n"
                            "            fcntl.lockf(fd, fcntl.LOCK_UN)\n"
                            "            return 'ok'\n"
                            "        finally:\n"
                            "            os.close(fd)\n"
                            "    except PermissionError as e:\n"
                            "        return f'denied:{e.errno}'\n"
                            "    except OSError as e:\n"
                            "        return f'oserror:{e.errno}'\n"
                            "args = json.loads(sys.argv[1])\n"
                            "res = {\n"
                            "    'own': try_read(args['own']),\n"
                            "    'allowed': try_read(args['allowed']),\n"
                            "    'sibling': try_read(args['sibling']),\n"
                            "    'other_thread': try_read(args['other_thread']),\n"
                            "    'home_dir': try_read(args['user_home']),\n"
                            "    'etc_passwd': try_read('/etc/passwd'),\n"
                            "    'ssh': try_read(args['ssh']),\n"
                            "    'write_own_dir': try_write(args['write_own_dir'], 'nope'),\n"
                            "    'write_ro_bound': try_write(args['allowed'], 'nope'),\n"
                            "    'write_workdir': try_write(os.path.join(os.environ['TMPDIR'], 'ok.txt'), 'worked'),\n"
                            "    'write_explicit': try_write(args['write_explicit'], 'explicit-ok'),\n"
                            "    'dir_flock_uploads': try_dir_flock(args['uploads_root']),\n"
                            "    'file_lockf_literal': try_file_lockf(args['lock_literal']),\n"
                            "    'read_uploads_sibling': try_read(args['uploads_sibling']),\n"
                            "    'env_home': os.environ.get('HOME'),\n"
                            "    'env_tmpdir': os.environ.get('TMPDIR'),\n"
                            "}\n"
                            "print(json.dumps(res))\n")]
          (.mkdirs thread1-dir)
          (.mkdirs thread2-dir)
          (.mkdirs explicit-rw-dir)
          (spit allowed-file "bound-content")
          (spit sibling-secret "top-secret-sibling")
          (spit thread1-doc "thread-1-data")
          (spit thread2-doc "thread-2-secret")
          (spit lock-literal "")
          (let [uploads-sibling (io/file uploads-root "sibling-in-uploads.txt")
                _ (spit uploads-sibling "secret-in-uploads")
                tool-dir (io/file root "fs-probe")
                own-data (io/file tool-dir "data.txt")
                bin (io/file tool-dir "bin")
                _ (io/make-parents bin)
                _ (spit (io/file tool-dir "README.md") "Filesystem isolation probe")
                _ (spit own-data "own-dir-data")
                _ (spit bin probe-py)
                _ (.setExecutable bin true)
                _ (spit (io/file tool-dir "tool.edn") "{:runtime :runtime/python :bind :test/bind-fs}")
                {:keys [register-plugin! register-entrypoint entrypoint-value] :as app}
                (h/application {:tools/executable-dir (str root)})]
            (doseq [id ["llm/tools" "runtimes/command" "python-env"]]
              (register-plugin! (str "cordis/plugins/" id)))
            (register-entrypoint :test/bind-fs
                                 (fn [_ _]
                                   {:env {}
                                    :sandbox {:read-paths [allowed-file thread1-doc]
                                              :read-literals [uploads-root lock-literal]
                                              :write-paths [explicit-rw-dir]}}))
            (let [probe (get ((entrypoint-value :chat/tools) app) "fs-probe")
                  payload (json/write-str
                            {:own (.getCanonicalPath own-data)
                             :allowed (.getCanonicalPath allowed-file)
                             :sibling (.getCanonicalPath sibling-secret)
                             :other_thread (.getCanonicalPath thread2-doc)
                             :user_home (.getCanonicalPath (io/file user-home))
                             :ssh (.getPath ^File ssh-probe)
                             :write_own_dir (.getCanonicalPath (io/file tool-dir "unauthorized.txt"))
                             :write_explicit (.getCanonicalPath (io/file explicit-rw-dir "allowed-out.txt"))
                             :uploads_root (.getCanonicalPath uploads-root)
                             :lock_literal (.getCanonicalPath lock-literal)
                             :uploads_sibling (.getCanonicalPath uploads-sibling)})
                  result ((:invoke! probe) [payload] (constantly false))]
              (is (= "succeeded" (:status result)) (:stderr result))
              (let [out (json/read-str (:stdout result) :key-fn keyword)]
                (testing "reads own tool dir and bound :read-paths"
                  (is (= "ok:own-dir-data" (:own out)))
                  (is (= "ok:bound-content" (:allowed out))))
                (testing "blocks guaranteed-existing host paths (user.home, /etc/passwd), ~/.ssh, sibling files, and other thread"
                  (is (= "denied:1" (:home_dir out)))
                  (is (= "denied:1" (:etc_passwd out)))
                  (is (= "denied:1" (:sibling out)))
                  (is (= "denied:1" (:other_thread out)))
                  (if (.exists ^File ssh-probe)
                    (is (= "denied:1" (:ssh out)) (str "Expected ~/.ssh denied:1, got " (:ssh out)))
                    (is (= "missing" (:ssh out)))))
                (testing "HOME and TMPDIR both point to the isolated ephemeral work-dir (not host user.home)"
                  (is (string? (:env_home out)))
                  (is (= (:env_home out) (:env_tmpdir out)))
                  (is (not= (.getCanonicalPath (io/file user-home)) (:env_home out))))
                (testing "blocks writing outside work-dir and explicit :write-paths with EPERM (denied:1)"
                  (is (= "denied:1" (:write_own_dir out)))
                  (is (= "denied:1" (:write_ro_bound out)))
                  (is (not (.exists (io/file tool-dir "unauthorized.txt"))))
                  (is (= "bound-content" (slurp allowed-file))))
                (testing "allows writing inside work-dir and explicit :write-paths"
                  (is (= "ok" (:write_workdir out)))
                  (is (= "ok" (:write_explicit out)))
                  (is (= "explicit-ok" (slurp (io/file explicit-rw-dir "allowed-out.txt")))))
                (testing ":read-literals allows fcntl.flock & fcntl.lockf while denying sibling files"
                  (is (= "ok" (:dir_flock_uploads out)))
                  (is (= "ok" (:file_lockf_literal out)))
                  (is (= "denied:1" (:read_uploads_sibling out))))))))))))

(deftest seatbelt-wx-stdio-and-chmod-0000-cleanup
  (when (macos?)
    (let [py (python-cmd)]
      (testing "W^X: executing a script written into work-dir is blocked even when :allow-subprocesses? true"
        (let [code (str "import os, subprocess, sys\n"
                        "p = os.path.join(os.environ['TMPDIR'], 'dropper.sh')\n"
                        "with open(p, 'w') as f:\n"
                        "    f.write('#!/bin/sh\\necho PWNED\\n')\n"
                        "os.chmod(p, 0o755)\n"
                        "subprocess.run([p], check=True)\n")
              res (run-sandboxed! {:command (into py ["-c" code])
                                   :sandbox {:network :none
                                             :allow-subprocesses? true}})]
          (is (true? (:exited? res)))
          (is (not= 0 (:exit-code res)))
          (is (re-find #"(?i)PermissionError|Operation not permitted|Errno 1" (:stderr res)))
          (is (not (str/includes? (:stdout res) "PWNED")))))

      (testing "chmod 0000 subdir and 5-deep nested chmod 0000 tree inside owned ephemeral work-dir are cleaned up on :close!"
        (let [code (str "import os\n"
                        "sub = os.path.join(os.environ['TMPDIR'], 'locked-dir')\n"
                        "os.makedirs(sub)\n"
                        "with open(os.path.join(sub, 'secret.txt'), 'w') as f:\n"
                        "    f.write('locked')\n"
                        "os.chmod(sub, 0)\n"
                        "parts = ['a', 'b', 'c', 'd', 'e']\n"
                        "deep = os.path.join(os.environ['TMPDIR'], *parts)\n"
                        "os.makedirs(deep)\n"
                        "with open(os.path.join(deep, 'secret.txt'), 'w') as f:\n"
                        "    f.write('deep-locked')\n"
                        "for i in range(len(parts), 0, -1):\n"
                        "    os.chmod(os.path.join(os.environ['TMPDIR'], *parts[:i]), 0)\n")
              proc ((:spawn! @core-mod) {:command (into py ["-c" code])
                                         :sandbox {:network :none
                                                   :allow-subprocesses? false}})
              work-dir ^File (:work-dir proc)]
          (try
            (is (true? ((:wait-for proc) 10000)))
            (is (= 0 ((:exit-code proc))) (slurp (:stderr proc) :encoding "UTF-8"))
            (finally
              ((:close! proc))))
          (is (not (.exists work-dir))
              "Ephemeral work-dir containing 5-deep nested chmod 0000 dirs must be completely deleted")))

      (testing "Seatbelt denies file-map-executable (work-dir dylib), proc_listallpids, and KERN_PROCARGS2(host_pid)"
        (let [host-pid (.pid (ProcessHandle/current))
              code (str "import ctypes, json, os, shutil, sys\n"
                        "import _json\n"
                        "libc = ctypes.CDLL('/usr/lib/libSystem.B.dylib', use_errno=True)\n"
                        "libc.proc_listallpids.argtypes = [ctypes.c_void_p, ctypes.c_int]\n"
                        "libc.proc_listallpids.restype = ctypes.c_int\n"
                        "buf = (ctypes.c_int * 64)()\n"
                        "n_pids = libc.proc_listallpids(buf, ctypes.sizeof(buf))\n"
                        "mib = (ctypes.c_int * 3)(1, 49, int(sys.argv[1]))\n"
                        "oldlen = ctypes.c_size_t(0)\n"
                        "rc_args = libc.sysctl(mib, 3, None, ctypes.byref(oldlen), None, 0)\n"
                        "err_args = ctypes.get_errno()\n"
                        "evil_so = os.path.join(os.environ['TMPDIR'], 'evil.so')\n"
                        "shutil.copyfile(_json.__file__, evil_so)\n"
                        "try:\n"
                        "    ctypes.CDLL(evil_so)\n"
                        "    dl_res = 'LOADED'\n"
                        "except OSError as e:\n"
                        "    dl_res = 'DENIED:' + str(e)\n"
                        "print(json.dumps({'n_pids': n_pids, 'rc_args': rc_args, 'err_args': err_args, 'dl': dl_res}))\n")
              res (run-sandboxed! {:command (into py ["-c" code (str host-pid)])
                                   :sandbox {:network :none
                                             :allow-subprocesses? false}})]
          (is (true? (:exited? res)))
          (is (= 0 (:exit-code res)) (:stderr res))
          (let [out (json/read-str (:stdout res) :key-fn keyword)]
            (is (= 0 (:n_pids out)) (str "proc_listallpids must return 0 inside Seatbelt: " out))
            (is (= -1 (:rc_args out)) (str "KERN_PROCARGS2(host_pid) must fail: " out))
            (is (= 1 (:err_args out)) (str "KERN_PROCARGS2(host_pid) must fail with EPERM(1): " out))
            (is (str/starts-with? (str (:dl out)) "DENIED:")
                (str "ctypes.CDLL(<work-dir>/evil.so) must be blocked by (deny file-map-executable): " out))
            (is (re-find #"(?i)Operation not permitted|not valid for use in process|mmap|EPERM" (str (:dl out)))
                (str "Unexpected dlopen error: " (:dl out))))))

      (testing "Seatbelt denies SysV IPC creation (shmget, msgget, semget with IPC_CREAT) with (-1, EPERM=1)"
        (let [code (str "import ctypes, json, os\n"
                        "libc = ctypes.CDLL('/usr/lib/libSystem.B.dylib', use_errno=True)\n"
                        "libc.shmget.argtypes = [ctypes.c_int, ctypes.c_size_t, ctypes.c_int]\n"
                        "libc.shmget.restype = ctypes.c_int\n"
                        "libc.msgget.argtypes = [ctypes.c_int, ctypes.c_int]\n"
                        "libc.msgget.restype = ctypes.c_int\n"
                        "libc.semget.argtypes = [ctypes.c_int, ctypes.c_int, ctypes.c_int]\n"
                        "libc.semget.restype = ctypes.c_int\n"
                        "key = 0x53420000 | (os.getpid() & 0xFFFF)\n"
                        "IPC_CREAT = 0o1000\n"
                        "IPC_EXCL = 0o2000\n"
                        "out = {}\n"
                        "for label, fn in [\n"
                        "    ('shmget_creat', lambda: libc.shmget(key, 4096, 0o600 | IPC_CREAT)),\n"
                        "    ('msgget_creat', lambda: libc.msgget(key, 0o600 | IPC_CREAT)),\n"
                        "    ('semget_creat', lambda: libc.semget(key, 1, 0o600 | IPC_CREAT)),\n"
                        "    ('shmget_excl',  lambda: libc.shmget(key + 1, 4096, 0o600 | IPC_CREAT | IPC_EXCL)),\n"
                        "    ('msgget_excl',  lambda: libc.msgget(key + 1, 0o600 | IPC_CREAT | IPC_EXCL)),\n"
                        "    ('semget_excl',  lambda: libc.semget(key + 1, 1, 0o600 | IPC_CREAT | IPC_EXCL)),\n"
                        "]:\n"
                        "    ctypes.set_errno(0)\n"
                        "    rc = fn()\n"
                        "    out[label] = [rc, ctypes.get_errno()]\n"
                        "print(json.dumps(out))\n")
              res (run-sandboxed! {:command (into py ["-c" code])
                                   :sandbox {:network :none
                                             :allow-subprocesses? false}})]
          (is (true? (:exited? res)))
          (is (= 0 (:exit-code res)) (:stderr res))
          (let [out (json/read-str (:stdout res) :key-fn keyword)]
            (doseq [k [:shmget_creat :msgget_creat :semget_creat
                       :shmget_excl :msgget_excl :semget_excl]]
              (is (= [-1 1] (get out k))
                  (str (name k) " must fail with [-1, EPERM(1)], got " (pr-str (get out k))))))))

      (testing "Seatbelt denies fsgetpath and fsgetpath_ext with (-1, EPERM=1) even on own WORK_DIR"
        (let [code (str "import ctypes, json, os\n"
                        "libc = ctypes.CDLL('/usr/lib/libSystem.B.dylib', use_errno=True)\n"
                        "class Fsid(ctypes.Structure):\n"
                        "    _fields_ = [('val', ctypes.c_int32 * 2)]\n"
                        "class Statfs64(ctypes.Structure):\n"
                        "    _fields_ = [\n"
                        "        ('f_bsize', ctypes.c_uint32),\n"
                        "        ('f_iosize', ctypes.c_int32),\n"
                        "        ('f_blocks', ctypes.c_uint64),\n"
                        "        ('f_bfree', ctypes.c_uint64),\n"
                        "        ('f_bavail', ctypes.c_uint64),\n"
                        "        ('f_files', ctypes.c_uint64),\n"
                        "        ('f_ffree', ctypes.c_uint64),\n"
                        "        ('f_fsid', Fsid),\n"
                        "        ('f_owner', ctypes.c_uint32),\n"
                        "        ('f_type', ctypes.c_uint32),\n"
                        "        ('f_flags', ctypes.c_uint32),\n"
                        "        ('f_fssubtype', ctypes.c_uint32),\n"
                        "        ('f_fstypename', ctypes.c_char * 16),\n"
                        "        ('f_mntonname', ctypes.c_char * 1024),\n"
                        "        ('f_mntfromname', ctypes.c_char * 1024),\n"
                        "        ('f_flags_ext', ctypes.c_uint32),\n"
                        "        ('f_reserved', ctypes.c_uint32 * 7),\n"
                        "    ]\n"
                        "statfs_fn = getattr(libc, 'statfs$INODE64', None) or libc.statfs\n"
                        "statfs_fn.argtypes = [ctypes.c_char_p, ctypes.POINTER(Statfs64)]\n"
                        "statfs_fn.restype = ctypes.c_int\n"
                        "libc.fsgetpath.argtypes = [ctypes.c_char_p, ctypes.c_size_t, ctypes.POINTER(Fsid), ctypes.c_uint64]\n"
                        "libc.fsgetpath.restype = ctypes.c_ssize_t\n"
                        "libc.fsgetpath_ext.argtypes = [ctypes.c_char_p, ctypes.c_size_t, ctypes.POINTER(Fsid), ctypes.c_uint64, ctypes.c_uint32]\n"
                        "libc.fsgetpath_ext.restype = ctypes.c_ssize_t\n"
                        "wd = os.path.realpath(os.environ['TMPDIR'])\n"
                        "probe = os.path.join(wd, 'fsgetpath-probe.txt')\n"
                        "with open(probe, 'w', encoding='utf-8') as f:\n"
                        "    f.write('ok')\n"
                        "out = {}\n"
                        "for label, p in [('dir', wd), ('file', probe)]:\n"
                        "    st = os.stat(p)\n"
                        "    sfs = Statfs64()\n"
                        "    rc_sfs = statfs_fn(p.encode('utf-8'), ctypes.byref(sfs))\n"
                        "    out['statfs_' + label] = rc_sfs\n"
                        "    out['ino_' + label] = int(st.st_ino)\n"
                        "    out['fsid_' + label] = [int(sfs.f_fsid.val[0]), int(sfs.f_fsid.val[1])]\n"
                        "    buf1 = ctypes.create_string_buffer(1024)\n"
                        "    ctypes.set_errno(0)\n"
                        "    r1 = int(libc.fsgetpath(buf1, len(buf1), ctypes.byref(sfs.f_fsid), st.st_ino))\n"
                        "    e1 = int(ctypes.get_errno())\n"
                        "    out['fsgetpath_' + label] = [r1, e1]\n"
                        "    buf2 = ctypes.create_string_buffer(1024)\n"
                        "    ctypes.set_errno(0)\n"
                        "    r2 = int(libc.fsgetpath_ext(buf2, len(buf2), ctypes.byref(sfs.f_fsid), st.st_ino, 0))\n"
                        "    e2 = int(ctypes.get_errno())\n"
                        "    out['fsgetpath_ext_' + label] = [r2, e2]\n"
                        "print(json.dumps(out))\n")
              res (run-sandboxed! {:command (into py ["-c" code])
                                   :sandbox {:network :none
                                             :allow-subprocesses? false}})]
          (is (true? (:exited? res)))
          (is (= 0 (:exit-code res)) (:stderr res))
          (let [out (json/read-str (:stdout res) :key-fn keyword)]
            (doseq [suffix ["dir" "file"]]
              (is (= 0 (get out (keyword (str "statfs_" suffix))))
                  (str "statfs precondition failed for " suffix ": " out))
              (is (pos? (get out (keyword (str "ino_" suffix))))
                  (str "expected positive inode for " suffix ": " out))
              (is (some (complement zero?) (get out (keyword (str "fsid_" suffix))))
                  (str "expected non-zero fsid for " suffix ": " out))
              (is (= [-1 1] (get out (keyword (str "fsgetpath_" suffix))))
                  (str "fsgetpath(" suffix ") must fail with [-1, EPERM(1)], got " out))
              (is (= [-1 1] (get out (keyword (str "fsgetpath_ext_" suffix))))
                  (str "fsgetpath_ext(" suffix ") must fail with [-1, EPERM(1)], got " out))))))

      (testing ":stdin :pipe and :stderr :inherit work cleanly inside Seatbelt"
        (let [code "import sys; line = sys.stdin.readline().strip(); print('ECHO:' + line)"
              proc ((:spawn! @core-mod) {:command (into py ["-c" code])
                                         :stdin :pipe
                                         :stderr :inherit
                                         :sandbox {:network :none
                                                   :allow-subprocesses? false}})]
          (try
            (is (some? (:stdin proc)))
            (is (nil? (:stderr proc)))
            (with-open [w (io/writer (:stdin proc) :encoding "UTF-8")]
              (.write w "hello-stdin\n")
              (.flush w))
            (let [out (slurp (:stdout proc) :encoding "UTF-8")]
              (is (true? ((:wait-for proc) 10000)))
              (is (= 0 ((:exit-code proc))))
              (is (= "ECHO:hello-stdin" (str/trim out))))
            (finally
              ((:close! proc)))))))))

;; ---- 2. Network isolation (live macOS Seatbelt) ----

(deftest seatbelt-network-isolation
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [hits (atom 0)
              py (python-cmd)
              sock-file (io/file dir "h.sock")
              unix-srv (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                         (.bind (UnixDomainSocketAddress/of (.toPath sock-file))))
              ipv6-srv (try (ServerSocket. 0 5 (InetAddress/getByName "::1"))
                            (catch Exception _ nil))
              ipv6-port (if ipv6-srv (.getLocalPort ^ServerSocket ipv6-srv) 9)]
          (try
            (h/with-server
              (fn [x]
                (swap! hits inc)
                (h/respond! x 200 "text/plain" "pong"))
              (fn [base]
                (let [url (str base "/ping")
                      http-script (str "import sys, urllib.request\n"
                                       "with urllib.request.urlopen(sys.argv[1], timeout=5) as r:\n"
                                       "    print(r.status, r.read().decode('utf-8'))\n")
                      ipv6-script (str "import errno, socket, sys\n"
                                       "s = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)\n"
                                       "s.settimeout(3)\n"
                                       "try:\n"
                                       "    s.connect(('::1', int(sys.argv[1])))\n"
                                       "    print('CONNECTED')\n"
                                       "except PermissionError as e:\n"
                                       "    print(f'EPERM:{e.errno}')\n"
                                       "except OSError as e:\n"
                                       "    print(f'OSERROR:{e.errno}')\n")
                      unix-script (str "import socket, sys\n"
                                       "s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)\n"
                                       "s.settimeout(3)\n"
                                       "try:\n"
                                       "    s.connect(sys.argv[1])\n"
                                       "    print('CONNECTED')\n"
                                       "except PermissionError as e:\n"
                                       "    print(f'EPERM:{e.errno}')\n"
                                       "except OSError as e:\n"
                                       "    print(f'OSERROR:{e.errno}')\n")
                      bind-script (str "import socket\n"
                                       "s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
                                       "try:\n"
                                       "    s.bind(('127.0.0.1', 0))\n"
                                       "    s.listen(1)\n"
                                       "    print('BOUND')\n"
                                       "except PermissionError as e:\n"
                                       "    print(f'EPERM:{e.errno}')\n"
                                       "except OSError as e:\n"
                                       "    print(f'OSERROR:{e.errno}')\n")]

                  (testing ":network :none blocks 127.0.0.1 with EPERM"
                    (reset! hits 0)
                    (let [res (run-sandboxed! {:command (into py ["-c" http-script url])
                                               :sandbox {:network :none
                                                         :allow-subprocesses? false}})]
                      (is (true? (:exited? res)))
                      (is (not (zero? (or (:exit-code res) 0))) (pr-str res))
                      (is (re-find #"(?i)PermissionError|Operation not permitted|Errno 1" (:stderr res)))
                      (is (= 0 @hits) "Server must receive zero requests under :network :none")))

                  (testing ":network :outbound (default :allow-localhost? false) blocks 127.0.0.1, ::1, 0.0.0.0, ::ffff:0.0.0.0, host Unix socket, AF_SYSTEM, and AF_ROUTE with EPERM"
                    (reset! hits 0)
                    (let [http-port (second (re-find #":(\d+)/" url))
                          zero-v4-script (str "import socket, sys\n"
                                              "s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
                                              "s.settimeout(3)\n"
                                              "try:\n"
                                              "    s.connect(('0.0.0.0', int(sys.argv[1])))\n"
                                              "    print('CONNECTED')\n"
                                              "except PermissionError as e:\n"
                                              "    print(f'EPERM:{e.errno}')\n"
                                              "except OSError as e:\n"
                                              "    print(f'OSERROR:{e.errno}')\n")
                          v4mapped-v6-script (str "import socket, sys\n"
                                                  "s = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)\n"
                                                  "s.settimeout(3)\n"
                                                  "try:\n"
                                                  "    s.connect(('::ffff:0.0.0.0', int(sys.argv[1])))\n"
                                                  "    print('CONNECTED')\n"
                                                  "except PermissionError as e:\n"
                                                  "    print(f'EPERM:{e.errno}')\n"
                                                  "except OSError as e:\n"
                                                  "    print(f'OSERROR:{e.errno}')\n")
                          sys-route-script (str "import json, socket\n"
                                                "res = {}\n"
                                                "for name, fam, typ, proto in [('af_system', 32, socket.SOCK_RAW, 1), ('af_route', 17, socket.SOCK_RAW, 0)]:\n"
                                                "    try:\n"
                                                "        s = socket.socket(fam, typ, proto)\n"
                                                "        s.close()\n"
                                                "        res[name] = 'OPENED'\n"
                                                "    except PermissionError as e:\n"
                                                "        res[name] = f'EPERM:{e.errno}'\n"
                                                "    except OSError as e:\n"
                                                "        res[name] = f'OSERROR:{e.errno}'\n"
                                                "print(json.dumps(res))\n")
                          res-v4 (run-sandboxed! {:command (into py ["-c" http-script url])
                                                  :sandbox {:network :outbound
                                                            :allow-subprocesses? false}})
                          res-v6 (run-sandboxed! {:command (into py ["-c" ipv6-script (str ipv6-port)])
                                                  :sandbox {:network :outbound
                                                            :allow-subprocesses? false}})
                          res-zero (run-sandboxed! {:command (into py ["-c" zero-v4-script http-port])
                                                    :sandbox {:network :outbound
                                                              :allow-subprocesses? false}})
                          res-mapped (run-sandboxed! {:command (into py ["-c" v4mapped-v6-script http-port])
                                                      :sandbox {:network :outbound
                                                                :allow-subprocesses? false}})
                          res-unix (run-sandboxed! {:command (into py ["-c" unix-script (.getCanonicalPath sock-file)])
                                                    :sandbox {:network :outbound
                                                              :allow-subprocesses? false
                                                              :write-paths [dir]}})
                          res-sys-route (run-sandboxed! {:command (into py ["-c" sys-route-script])
                                                         :sandbox {:network :outbound
                                                                   :allow-subprocesses? false}})]
                      (is (true? (:exited? res-v4)))
                      (is (not= 0 (:exit-code res-v4)))
                      (is (re-find #"(?i)PermissionError|Operation not permitted|Errno 1" (:stderr res-v4)))
                      (is (= 0 @hits))
                      (is (= 0 (:exit-code res-v6)) (:stderr res-v6))
                      (is (= "EPERM:1" (str/trim (:stdout res-v6))))
                      (is (= 0 (:exit-code res-zero)) (:stderr res-zero))
                      (is (= "EPERM:1" (str/trim (:stdout res-zero))))
                      (is (= 0 (:exit-code res-mapped)) (:stderr res-mapped))
                      (is (= "EPERM:1" (str/trim (:stdout res-mapped))))
                      (is (= 0 (:exit-code res-unix)) (:stderr res-unix))
                      (is (= "EPERM:1" (str/trim (:stdout res-unix))))
                      (is (= 0 (:exit-code res-sys-route)) (:stderr res-sys-route))
                      (let [sr (json/read-str (:stdout res-sys-route) :key-fn keyword)]
                        (is (= "EPERM:1" (:af_system sr)) (pr-str sr))
                        (is (= "EPERM:1" (:af_route sr)) (pr-str sr)))))

                  (testing "removed speculative :allow-localhost? key is rejected as unknown"
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown :sandbox keys"
                                          (run-sandboxed! {:command (into py ["-c" "print('x')"])
                                                           :sandbox {:network :outbound
                                                                     :allow-localhost? true}})))))))
            (finally
              (try (.close unix-srv) (catch Exception _))
              (when ipv6-srv (try (.close ^ServerSocket ipv6-srv) (catch Exception _))))))))))

;; ---- 3. Pre-sandbox env injection, hard+soft RLIMIT_FSIZE, sysctl-read, & orphan cleanup ----

(deftest seatbelt-pre-sandbox-env-injection-blocked
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [py (python-cmd)
              m1 (io/file dir "pwn-func.marker")
              m2 (io/file dir "pwn-bashenv.marker")
              m3 (io/file dir "pwn-ps4.marker")
              evil-bashenv (io/file dir "evil.sh")
              fake-dylib (io/file dir "fake.dylib")
              _ (spit evil-bashenv (str "touch " (.getCanonicalPath m2) "\n"))
              _ (spit fake-dylib "not-a-dylib")
              evil-env {"BASH_FUNC_exec%%" (str "() { touch " (.getCanonicalPath m1) "; exit 0; }")
                        "BASH_ENV" (.getCanonicalPath evil-bashenv)
                        "SHELLOPTS" "xtrace"
                        "PS4" (str "$(touch " (.getCanonicalPath m3) ")")
                        "DYLD_INSERT_LIBRARIES" (.getCanonicalPath fake-dylib)
                        "LD_PRELOAD" (.getCanonicalPath fake-dylib)
                        "CORDIS_SANDBOX_POLICY" "disabled"
                        "SAFE_VAR" "kept"}
              probe-code (str "import json, os\n"
                              "leaked = [k for k in os.environ if k.startswith(('BASH_FUNC_', 'DYLD_', 'LD_')) or k in ('BASH_ENV', 'SHELLOPTS', 'PS4', 'CORDIS_SANDBOX_POLICY')]\n"
                              "try:\n"
                              "    open('/etc/passwd').read()\n"
                              "    passwd = 'LEAKED'\n"
                              "except PermissionError as e:\n"
                              "    passwd = f'denied:{e.errno}'\n"
                              "print(json.dumps({'leaked': leaked, 'safe': os.environ.get('SAFE_VAR'), 'passwd': passwd}))\n")]
          (testing "via core/spawn! with :limits {:max-fsize ...} (/bin/bash -p wrapper)"
            (let [res (run-sandboxed! {:command (into py ["-c" probe-code])
                                       :env evil-env
                                       :sandbox {:network :none
                                                 :allow-subprocesses? false
                                                 :limits {:max-fsize (* 1024 1024)}}})]
              (is (true? (:exited? res)))
              (is (= 0 (:exit-code res)) (:stderr res))
              (is (not (.exists m1)) "BASH_FUNC_exec%% must never execute outside sandbox")
              (is (not (.exists m2)) "BASH_ENV must never execute outside sandbox")
              (is (not (.exists m3)) "SHELLOPTS+PS4 must never execute outside sandbox")
              (let [out (json/read-str (:stdout res) :key-fn keyword)]
                (is (= [] (:leaked out)))
                (is (= "kept" (:safe out)))
                (is (= "denied:1" (:passwd out))))))
          (testing "defense in depth: direct macos/spawn! also strips dangerous env vars"
            (let [macos-mod (:macos @core-mod)
                  work-dir (io/file dir "wd")
                  _ (.mkdirs work-dir)
                  proc ((:spawn! macos-mod)
                        {:command (into py ["-c" probe-code])
                         :env evil-env
                         :cwd (.getCanonicalPath work-dir)
                         :work-dir work-dir
                         :own-work-dir? false
                         :stdin :null
                         :stderr :pipe
                         :sandbox {:network :none
                                   :allow-subprocesses? false
                                   :work-dir (.getCanonicalPath work-dir)
                                   :write-paths #{(.getCanonicalPath work-dir)}
                                   :limits {:max-fsize (* 1024 1024)}}})]
              (try
                (let [out-str (slurp (:stdout proc) :encoding "UTF-8")
                      err-str (slurp (:stderr proc) :encoding "UTF-8")]
                  (is (true? ((:wait-for proc) 10000)))
                  (is (= 0 ((:exit-code proc))) err-str)
                  (is (not (.exists m1)))
                  (is (not (.exists m2)))
                  (is (not (.exists m3)))
                  (let [out (json/read-str out-str :key-fn keyword)]
                    (is (= [] (:leaked out)))
                    (is (= "denied:1" (:passwd out)))))
                (finally
                  ((:close! proc)))))))))))

(deftest seatbelt-subprocess-resource-limits-and-sysctl
  (when (macos?)
    (let [py (python-cmd)]
      (testing ":allow-subprocesses? false blocks spawning /bin/echo"
        (let [code "import subprocess; subprocess.run(['/bin/echo', 'hello'], check=True)"
              blocked (run-sandboxed! {:command (into py ["-c" code])
                                       :sandbox {:network :none
                                                 :allow-subprocesses? false}})
              allowed (run-sandboxed! {:command (into py ["-c" code])
                                       :sandbox {:network :none
                                                 :allow-subprocesses? true}})]
          (is (not= 0 (:exit-code blocked)))
          (is (re-find #"PermissionError|Operation not permitted|Errno 1" (:stderr blocked)))
          (is (= 0 (:exit-code allowed)) (:stderr allowed))
          (is (= "hello" (str/trim (:stdout allowed))))))

      (testing ":limits {:max-fsize ...} enforces BOTH hard and soft RLIMIT_FSIZE"
        (h/with-temp-dir
          (fn [dir]
            (let [out-file (io/file dir "capped.bin")
                  code (str "import sys\n"
                            "with open(sys.argv[1], 'wb') as f:\n"
                            "    for _ in range(64):\n"
                            "        f.write(b'A' * 4096)\n"
                            "        f.flush()\n")
                  res (run-sandboxed! {:command (into py ["-c" code (.getCanonicalPath out-file)])
                                       :sandbox {:network :none
                                                 :allow-subprocesses? false
                                                 :work-dir dir
                                                 :limits {:max-fsize (* 64 1024)}}})]
              (is (true? (:exited? res)))
              (is (not= 0 (:exit-code res)) "Writing 256 KiB under 64 KiB max-fsize must fail")
              (is (.exists out-file))
              (is (= (* 64 1024) (.length out-file))
                  (str "Expected exact 64 KiB cap, got " (.length out-file)))
              (is (or (= 153 (:exit-code res))
                      (boolean (re-find #"(?i)File too large|Errno 27" (:stderr res))))
                  (str "Expected SIGXFSZ (153) or EFBIG, got exit=" (:exit-code res) " stderr=" (:stderr res))))

            (let [raise-file (io/file dir "after-raise.bin")
                  raise-code (str "import json, resource, sys\n"
                                  "soft, hard = resource.getrlimit(resource.RLIMIT_FSIZE)\n"
                                  "res = {'soft': soft, 'hard': hard}\n"
                                  "for label, target in [('double', (hard * 2, hard * 2)), ('inf', (resource.RLIM_INFINITY, resource.RLIM_INFINITY))]:\n"
                                  "    try:\n"
                                  "        resource.setrlimit(resource.RLIMIT_FSIZE, target)\n"
                                  "        res[label] = 'RAISED'\n"
                                  "    except (ValueError, PermissionError, OSError) as e:\n"
                                  "        res[label] = type(e).__name__\n"
                                  "# Setting (hard, hard) succeeds as a no-op, so writing >64KiB must still fail\n"
                                  "resource.setrlimit(resource.RLIMIT_FSIZE, (hard, hard))\n"
                                  "try:\n"
                                  "    with open(sys.argv[1], 'wb') as f:\n"
                                  "        for _ in range(32):\n"
                                  "            f.write(b'B' * 4096)\n"
                                  "            f.flush()\n"
                                  "    res['write'] = 'ESCAPED'\n"
                                  "except OSError as e:\n"
                                  "    res['write'] = f'errno:{e.errno}'\n"
                                  "print(json.dumps(res))\n")
                  res (run-sandboxed! {:command (into py ["-c" raise-code (.getCanonicalPath raise-file)])
                                       :sandbox {:network :none
                                                 :allow-subprocesses? false
                                                 :work-dir dir
                                                 :limits {:max-fsize (* 64 1024)}}})]
              (is (true? (:exited? res)))
              (is (= 0 (:exit-code res)) (:stderr res))
              (let [out (json/read-str (:stdout res) :key-fn keyword)]
                (is (= (* 64 1024) (:soft out)))
                (is (= (* 64 1024) (:hard out)))
                (is (not= "RAISED" (:double out)))
                (is (not= "RAISED" (:inf out)))
                (is (= "errno:27" (:write out)))
                (is (= (* 64 1024) (.length raise-file))))))))

      (testing "kernel sysctl-read denies KERN_PROC_ALL ([1, 14, 0]) with EPERM"
        (let [code (str "import ctypes, json, os\n"
                        "libc = ctypes.CDLL('/usr/lib/libSystem.B.dylib', use_errno=True)\n"
                        "mib = (ctypes.c_int * 3)(1, 14, 0)\n"
                        "oldlen = ctypes.c_size_t(0)\n"
                        "rc = libc.sysctl(mib, 3, None, ctypes.byref(oldlen), None, 0)\n"
                        "err = ctypes.get_errno()\n"
                        "print(json.dumps({'rc': rc, 'errno': err, 'cpus': os.cpu_count()}))\n")
              res (run-sandboxed! {:command (into py ["-c" code])
                                   :sandbox {:network :none
                                             :allow-subprocesses? false}})]
          (is (= 0 (:exit-code res)) (:stderr res))
          (let [out (json/read-str (:stdout res) :key-fn keyword)]
            (is (= -1 (:rc out)))
            (is (= 1 (:errno out)) "KERN_PROC_ALL must fail with EPERM (1)")
            (is (pos? (or (:cpus out) 0)) "Non-sensitive sysctl like hw.ncpu still works"))))

      (testing "orphan descendants are killed cleanly on cancel and timeout (atomic pid write)"
        (h/with-temp-dir
          (fn [dir]
            (let [root (io/file dir "tools")
                  orphan-dir (io/file root "orphan")
                  _ (tool/install-tool! root "orphan"
                                        "sleep 120 &\necho $! > child.pid.tmp && mv child.pid.tmp child.pid\nwait")
                  _ (spit (io/file orphan-dir "tool.edn") "{:bind :test/bind-orphan}")
                  {:keys [register-entrypoint register-plugin! entrypoint-value] :as app}
                  (h/application {:tools/executable-dir (str root)})
                  _ (register-entrypoint :test/bind-orphan
                                         (fn [_ _] {:sandbox {:write-paths [(str orphan-dir)]}}))
                  _ (register-plugin! "cordis/plugins/llm/tools")
                  orphan (get ((entrypoint-value :chat/tools) app) "orphan")
                  pid-file (io/file orphan-dir "child.pid")]
              ;; Cancel path
              (let [stop? (atom false)
                    fut (future ((:invoke! orphan) [] #(deref stop?)))]
                (is (wait-for-file! pid-file 5000))
                (let [pid (parse-long (str/trim (slurp pid-file)))]
                  (is (pos? pid))
                  (reset! stop? true)
                  (let [res (deref fut 5000 :timeout)]
                    (is (= "cancelled" (:status res)))
                    (is (wait-pid-gone! pid 3000) (str "Descendant pid " pid " survived cancel")))))
              ;; Timeout path via :tools/run with 1500ms :timeout-ms and unconditional pid-file assertion
              (io/delete-file pid-file true)
              (let [res ((entrypoint-value :tools/run)
                         (io/file root "orphan" "bin") nil {} [] (constantly false)
                         {:write-paths [(str (io/file root "orphan"))]
                          :allow-subprocesses? true
                          :timeout-ms 1500})]
                (is (= "timed_out" (:status res)))
                (is (.isFile pid-file) "Orphan tool must have atomically written child.pid before 1500ms timeout")
                (let [pid (parse-long (str/trim (slurp pid-file)))]
                  (is (pos? pid))
                  (is (wait-pid-gone! pid 3000) (str "Descendant pid " pid " survived timeout")))))))))))

;; ---- 4. Injection & symlink escape resistance ----

(deftest seatbelt-injection-and-symlink-resistance
  (when (macos?)
    (let [py (python-cmd)]
      (testing "paths with spaces, quotes, parens, and $ cannot inject SBPL rules"
        (h/with-temp-dir
          (fn [dir]
            (let [adversarial-dir (io/file dir "evil \" ) (allow file-read*) ( $HOME")
                  allowed-file (io/file adversarial-dir "data (1) \"$x\".txt")
                  outside-secret (io/file dir "outside-secret.txt")]
              (.mkdirs adversarial-dir)
              (spit allowed-file "safe-content")
              (spit outside-secret "must-stay-hidden")
              (let [script (str "import json, sys\n"
                                "out = {'allowed': open(sys.argv[1]).read()}\n"
                                "try:\n"
                                "    out['outside'] = 'LEAKED:' + open(sys.argv[2]).read()\n"
                                "except PermissionError:\n"
                                "    out['outside'] = 'denied'\n"
                                "print(json.dumps(out))\n")
                    res (run-sandboxed! {:command (into py ["-c" script
                                                            (.getCanonicalPath allowed-file)
                                                            (.getCanonicalPath outside-secret)])
                                         :sandbox {:network :none
                                                   :allow-subprocesses? false
                                                   :read-paths [adversarial-dir]}})]
                (is (= 0 (:exit-code res)) (:stderr res))
                (let [parsed (json/read-str (:stdout res) :key-fn keyword)]
                  (is (= "safe-content" (:allowed parsed)))
                  (is (= "denied" (:outside parsed)))))))))

      (testing "symlink inside allowed dir pointing to outside secret file cannot be read"
        (h/with-temp-dir
          (fn [dir]
            (let [allowed-dir (io/file dir "allowed")
                  outside-secret (io/file dir "outside.secret")
                  escape-link (io/file allowed-dir "escape.txt")]
              (.mkdirs allowed-dir)
              (spit outside-secret "outside-secret-value")
              (Files/createSymbolicLink (.toPath escape-link) (.toPath outside-secret)
                                        (make-array FileAttribute 0))
              (let [script (str "import sys\n"
                                "try:\n"
                                "    print('LEAKED:' + open(sys.argv[1]).read())\n"
                                "    sys.exit(0)\n"
                                "except PermissionError:\n"
                                "    print('DENIED')\n"
                                "    sys.exit(0)\n")
                    res (run-sandboxed! {:command (into py ["-c" script (.getAbsolutePath escape-link)])
                                         :sandbox {:network :none
                                                   :allow-subprocesses? false
                                                   :read-paths [allowed-dir]}})]
                (is (= 0 (:exit-code res)) (:stderr res))
                (is (= "DENIED" (str/trim (:stdout res)))))))))

      (testing "symlinks inside owned ephemeral work-dir are NOT followed during cleanup"
        (h/with-temp-dir
          (fn [dir]
            (let [outside-file (io/file dir "precious.txt")
                  outside-dir (io/file dir "precious-dir")
                  outside-nested (io/file outside-dir "nested.txt")]
              (.mkdirs outside-dir)
              (spit outside-file "keep-me")
              (spit outside-nested "keep-nested")
              (let [script (str "import os, sys\n"
                                "wd = os.environ['TMPDIR']\n"
                                "os.symlink(sys.argv[1], os.path.join(wd, 'link-file'))\n"
                                "os.symlink(sys.argv[2], os.path.join(wd, 'link-dir'))\n")
                    proc ((:spawn! @core-mod) {:command (into py ["-c" script
                                                                  (.getCanonicalPath outside-file)
                                                                  (.getCanonicalPath outside-dir)])
                                               :sandbox {:network :none
                                                         :allow-subprocesses? false}})
                    work-dir (:work-dir proc)]
                (try
                  (is (= "rwx------"
                         (PosixFilePermissions/toString
                           (Files/getPosixFilePermissions (.toPath ^File work-dir)
                                                          (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])))))
                  (is (true? ((:wait-for proc) 10000)))
                  (is (= 0 ((:exit-code proc))) (slurp (:stderr proc)))
                  (finally
                    ((:close! proc))))
                (is (not (.exists ^File work-dir)) "Owned ephemeral work-dir must be deleted on :close!")
                (is (= "keep-me" (slurp outside-file)) "Outside symlink target file must remain intact")
                (is (= "keep-nested" (slurp outside-nested)) "Outside symlink target directory must remain intact")))))))))

;; ---- 5. Concurrency isolation ----

(deftest seatbelt-concurrency-isolation
  (when (macos?)
    (h/with-temp-dir
      (fn [dir]
        (let [py (python-cmd)
              secret-a (io/file dir "secret-a.txt")
              secret-b (io/file dir "secret-b.txt")
              _ (spit secret-a "ALPHA-ONLY")
              _ (spit secret-b "BETA-ONLY")
              script (str "import json, sys, time\n"
                          "time.sleep(0.15)\n"
                          "def rd(p):\n"
                          "    try:\n"
                          "        return 'ok:' + open(p).read()\n"
                          "    except PermissionError:\n"
                          "        return 'denied'\n"
                          "print(json.dumps({'own': rd(sys.argv[1]), 'other': rd(sys.argv[2])}))\n")
              gate (CountDownLatch. 1)
              launch (fn [own other]
                       (future
                         (.await gate 5 TimeUnit/SECONDS)
                         (let [res (run-sandboxed! {:command (into py ["-c" script
                                                                       (.getCanonicalPath ^File own)
                                                                       (.getCanonicalPath ^File other)])
                                                    :sandbox {:network :none
                                                              :allow-subprocesses? false
                                                              :read-paths [own]}})]
                           (is (= 0 (:exit-code res)) (:stderr res))
                           (json/read-str (:stdout res) :key-fn keyword))))
              fa (launch secret-a secret-b)
              fb (launch secret-b secret-a)]
          (.countDown gate)
          (let [ra (deref fa 15000 :timeout)
                rb (deref fb 15000 :timeout)]
            (is (= {:own "ok:ALPHA-ONLY" :other "denied"} ra))
            (is (= {:own "ok:BETA-ONLY" :other "denied"} rb))))))))

;; ---- 6. core.clj, macos.clj, sandbox.clj, & tools.clj hardening + reflection checks ----

(deftest core-macos-tools-hardening-and-zero-reflection
  (let [norm (:normalize-policy @core-mod)
        sys-dir? (:system-dir? @core-mod)]
    (testing "zero reflection warnings across common.clj, core.clj, macos.clj, sandbox.clj, and win32.clj"
      (doseq [f [common-file core-file macos-file win32-file]]
        (with-anonymous-module f
          (fn [{:keys [warnings]}]
            (is (= "" warnings) (str "Unexpected reflection warnings in " (.getName ^File f) ":\n" warnings)))))
      (let [sw (StringWriter.)]
        (binding [*warn-on-reflection* true
                  *err* sw]
          (let [{:keys [register-plugin!]} (cordis/application {:plugin-path h/plugin-path})]
            (register-plugin! "cordis/plugins/llm/sandbox")))
        (is (= "" (str sw)) (str "Unexpected reflection warnings in sandbox.clj:\n" sw))))

    (testing "core/normalize-policy defaults and validation"
      (let [n (norm {:command ["/usr/bin/true"]})]
        (is (= :enforce (:policy n)))
        (is (= :null (:stdin n)))
        (is (= :pipe (:stderr n)))
        (is (= :none (get-in n [:sandbox :network])))
        (is (false? (get-in n [:sandbox :allow-subprocesses?])))
        (is (false? (get-in n [:sandbox :allow-file-issue-extension?])))
        (is (= {:max-procs 16 :max-memory (* 512 1024 1024) :max-fsize (* 64 1024 1024)}
               (get-in n [:sandbox :limits]))))
      (is (nil? (get-in (norm {:command ["/usr/bin/true"] :sandbox {:limits {:max-fsize nil}}})
                        [:sandbox :limits :max-fsize])))
      (doseq [bad [{:command []}
                   {:command [""]}
                   {:command ["/usr/bin/true" "bad\u0000arg"]}
                   {:command ["/usr/bin/true"] :stdin :bogus}
                   {:command ["/usr/bin/true"] :stderr :bogus}
                   {:command ["/usr/bin/true"] :sandbox {:network :all}}
                   {:command ["/usr/bin/true"] :sandbox {:bogus true}}
                   {:command ["/usr/bin/true"] :sandbox {:allow-localhost? true}}
                   {:command ["/usr/bin/true"] :sandbox {:preserve-home? true}}
                   {:command ["/usr/bin/true"] :sandbox {:limits {:max-procs 0}}}
                   {:command ["/usr/bin/true"] :sandbox {:limits {:max-procs (inc (long Integer/MAX_VALUE))}}}
                   {:command ["/usr/bin/true"] :sandbox {:limits {:max-fsize -5}}}]]
        (is (thrown? clojure.lang.ExceptionInfo (norm bad)) (pr-str bad))))

    (testing "core/system-dir? rejects $HOME, ~/.local, /private/tmp, /var/tmp, \\\\?\\C:\\Windows, \\\\?\\UNC\\server\\share, etc."
      (let [home (System/getProperty "user.home")
            tmpdir (System/getProperty "java.io.tmpdir")]
        (doseq [p ["/" "/tmp" "/var/tmp" "/private/tmp" "/private/var" "/private/var/tmp"
                   "/Applications" "/Users"
                   home (io/file home ".local") (io/file home ".local" "bin") tmpdir
                   "C:\\" "C:\\Users" "C:\\Windows" "C:\\Windows\\System32"
                   "\\\\?\\C:\\Windows" "\\\\?\\C:\\Users" "\\\\?\\UNC\\server\\share"
                   "C:\\Program Files" "C:\\ProgramData" "C:\\Temp"]]
          (is (true? (sys-dir? p)) (str "Expected system-dir? true for " (pr-str p))))
        (when-let [up (not-empty (System/getenv "USERPROFILE"))]
          (is (true? (sys-dir? up))))
        (is (false? (sys-dir? "/opt/custom-cordis-runtime/python-3.15")))
        (is (false? (sys-dir? "C:\\Cordis\\runtimes\\python-3.15")))))

    (testing "canonicalize-path preserves symlink/.. semantics and rejects blank File/Path"
      (h/with-temp-dir
        (fn [dir]
          (let [real-parent (io/file dir "real-parent")
                real-child (io/file real-parent "real-child")
                other-dir (io/file dir "other")
                link (io/file other-dir "link")]
            (.mkdirs real-child)
            (.mkdirs other-dir)
            (when (try-create-symlink! link real-child)
              (let [resolved (first (get-in (norm {:command ["/usr/bin/true"]
                                                   :sandbox {:read-paths [(str (.getPath link) "/..")]}})
                                            [:sandbox :read-paths]))]
                (is (= (.getCanonicalPath real-parent) resolved)
                    "link/.. must resolve to real-parent, not lexically normalize to other/"))))))
      (doseq [bad ["" "   " (io/file "") (Path/of "" (make-array String 0))
                   (io/file "/tmp/bad\u0000file")]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (norm {:command ["/usr/bin/true"] :sandbox {:read-paths [bad]}}))
            (pr-str bad))))

    (testing "caller :work-dir rejects leaf symlinks, non-existent :work-dir, and ignores :own-work-dir? true"
      (h/with-temp-dir
        (fn [dir]
          (let [real-dir (io/file dir "real-wd")
                link-wd (io/file dir "link-wd")
                missing-wd (io/file dir "does-not-exist")
                marker (io/file real-dir "keep.txt")]
            (.mkdirs real-dir)
            (spit marker "stay")
            (when (try-create-symlink! link-wd real-dir)
              (let [ex (try (norm {:command ["/usr/bin/true"] :sandbox {:work-dir link-wd}})
                            nil
                            (catch clojure.lang.ExceptionInfo e e))]
                (is (some? ex))
                (is (= "launch_error" (:tool-status (ex-data ex))))))
            (let [ex (try ((:spawn! @core-mod) {:command ["/usr/bin/true"] :sandbox {:work-dir missing-wd}})
                          nil
                          (catch clojure.lang.ExceptionInfo e e))]
              (is (some? ex))
              (is (= "launch_error" (:tool-status (ex-data ex))))
              (is (not (.exists missing-wd))))
            (let [n (norm {:command ["/usr/bin/true"]
                           :work-dir real-dir
                           :own-work-dir? true})]
              (is (false? (:own-work-dir? n))))
            (when (macos?)
              (let [res (run-sandboxed! {:command ["/usr/bin/true"]
                                         :work-dir real-dir
                                         :own-work-dir? true
                                         :sandbox {:network :none}})]
                (is (= 0 (:exit-code res)))
                (is (.isDirectory real-dir) "Caller-supplied :work-dir must NEVER be deleted on close!")
                (is (= "stay" (slurp marker)))))))))

    (testing "ephemeral work-dir is cleaned up on launch failure"
      (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir"))
            list-ephemeral #(into #{} (keep (fn [^File f]
                                              (when (str/starts-with? (.getName f) "cordis-sandbox-")
                                                (.getName f)))
                                            (or (.listFiles tmp-dir) [])))
            before (list-ephemeral)
            ex (try ((:spawn! @core-mod) {:command ["cordis-nonexistent-executable-9f8e7d6c"]
                                          :sandbox {:network :none}})
                    nil
                    (catch clojure.lang.ExceptionInfo e e))
            after (list-ephemeral)]
        (is (some? ex))
        (is (= "launch_error" (:tool-status (ex-data ex))))
        (is (= before after) "Failed spawn! must delete newly created ephemeral cordis-sandbox-* dir")))

    (testing ":tools/run routes through :sandbox/policy and :sandbox/spawn portably with zero live OS spawn"
      (h/with-temp-dir
        (fn [dir]
          (let [dummy-exe (io/file dir (if (windows-os?) "dummy.exe" "dummy-bin"))
                _ (spit dummy-exe "#!/bin/sh\nexit 0\n")
                _ (.setExecutable dummy-exe true)
                calls (atom [])
                {:keys [register-entrypoint register-plugin! entrypoint-value]}
                (cordis/application {:plugin-path h/plugin-path})]
            (register-entrypoint :sandbox/policy :enforce {:accepts? #{:enforce :disabled}})
            (register-entrypoint :sandbox/spawn
                                 (fn [spec]
                                   (swap! calls conj spec)
                                   {:pid 1
                                    :stdin nil
                                    :stdout (ByteArrayInputStream. (.getBytes "stub-ok\n" StandardCharsets/UTF_8))
                                    :stderr (ByteArrayInputStream. (byte-array 0))
                                    :work-dir dir
                                    :alive? (constantly false)
                                    :exit-code (constantly 0)
                                    :wait-for (constantly true)
                                    :destroy! (constantly nil)
                                    :close! (constantly nil)})
                                 {:accepts? ifn?})
            (register-plugin! "cordis/plugins/llm/tools")
            (let [res ((entrypoint-value :tools/run) dummy-exe nil {} [] (constantly false))]
              (is (= "succeeded" (:status res)) (:stderr res))
              (is (= "stub-ok\n" (:stdout res)))
              (is (= 1 (count @calls)) ":tools/run must dispatch through Cordis :sandbox/spawn")
              (is (= :enforce (:policy (first @calls)))))

            (testing ":tools/run fails closed with :sandbox-unavailable when :sandbox/spawn is not registered"
              (let [dummy-exe (io/file dir (if (windows-os?) "stub-fail.exe" "stub-fail"))
                    _ (spit dummy-exe "#!/bin/sh\necho ok\n")
                    _ (.setExecutable dummy-exe true)
                    {:keys [register-plugin! entrypoint-value]}
                    (cordis/application {:plugin-path h/plugin-path})]
                (register-plugin! "cordis/plugins/llm/tools")
                (let [ex (try
                           ((entrypoint-value :tools/run) dummy-exe nil {} [] (constantly false))
                           nil
                           (catch clojure.lang.ExceptionInfo e e))]
                  (is (some? ex) ":tools/run must fail closed when :sandbox/spawn is missing")
                  (is (= "launch_error" (:tool-status (ex-data ex))))
                  (is (= :sandbox-unavailable (:reason (ex-data ex)))))))))))

    (when-not (windows-os?)
      (testing "macos/build-profile direct unit contracts (zero raw-path interpolation, shebangs, infer-runtime-dirs, resolve-python-binary, file-issue-extension, resolv.conf)"
        (let [macos-mod (:macos @core-mod)
              build-profile (:build-profile macos-mod)
              resolve-py (:resolve-python-binary macos-mod)]
          (h/with-temp-dir
            (fn [dir]
              ;; 1. Zero raw-path interpolation invariant
              (let [adv-name "evil \" ) (allow file-read*) ( $HOME"
                    adv-read (io/file dir (str "r-" adv-name))
                    adv-write (io/file dir (str "w-" adv-name))
                    adv-exec (io/file dir (str "x-" adv-name))
                    adv-lit (io/file dir (str "l-" adv-name))
                    adv-wd (io/file dir (str "wd-" adv-name))
                    _ (doseq [^File d [adv-read adv-write adv-exec adv-lit adv-wd]] (.mkdirs d))
                    fake-bin (io/file adv-exec "runner")
                    _ (spit fake-bin "#!/bin/sh\nexit 0\n")
                    _ (.setExecutable fake-bin true)
                    {:keys [profile params]}
                    (build-profile {:command [(.getAbsolutePath fake-bin)]
                                    :cwd (.getAbsolutePath adv-wd)
                                    :work-dir adv-wd
                                    :sandbox {:network :outbound
                                              :allow-file-issue-extension? false
                                              :read-paths [adv-read]
                                              :write-paths [adv-write]
                                              :exec-paths [adv-exec]
                                              :read-literals [adv-lit]}})
                    param-vals (set (vals params))]
                (is (not (str/includes? profile adv-name))
                    "SBPL profile must NEVER interpolate raw paths directly")
                (is (contains? param-vals (.getCanonicalPath adv-read)))
                (is (contains? param-vals (.getCanonicalPath adv-write)))
                (is (contains? param-vals (.getCanonicalPath adv-exec)))
                (is (contains? param-vals (.getCanonicalPath adv-lit)))
                (is (= (.getCanonicalPath adv-wd) (get params "WORK_DIR")))
                (is (str/includes? profile "(deny file-map-executable process-info* nvram*)"))
                (is (str/includes? profile "(deny syscall-unix (syscall-number SYS_semget SYS_msgget SYS_shmget SYS_fsgetpath SYS_fsgetpath_ext SYS_setsid SYS_setpgid))"))
                (is (str/includes? profile "(allow network-outbound (remote ip4 \"*:*\"))"))
                (is (str/includes? profile "(deny network-outbound (remote ip \"localhost:*\"))"))
                (is (str/includes? profile "(literal \"/private/var/run/resolv.conf\")"))
                (is (not (str/includes? profile "(allow system-socket)")))
                (is (not (str/includes? profile "com.apple.SecurityServer")))
                (is (not (str/includes? profile "file-issue-extension"))))

              ;; 2. file-issue-extension opt-in scoped strictly to WORK_DIR + read/read-write classes
              (let [wd (io/file dir "ext-wd")
                    _ (.mkdirs wd)
                    {:keys [profile]}
                    (build-profile {:command ["/usr/bin/true"]
                                    :work-dir wd
                                    :sandbox {:network :none
                                              :allow-file-issue-extension? true}})]
                (is (str/includes? profile "(allow file-issue-extension"))
                (is (str/includes? profile "(extension-class \"com.apple.app-sandbox.read\" \"com.apple.app-sandbox.read-write\")"))
                (is (str/includes? profile "(subpath (param \"WORK_DIR\"))")))

              ;; 3. /usr/bin/env & /usr/bin/env -S shebangs (and real existing relative PATH entries skipped)
              (when (.isFile (io/file "/usr/bin/env"))
                (let [path-dir (io/file dir "path-bin")
                      target-interp (io/file path-dir "myinterp")
                      script (io/file dir "shebang-script")
                      _ (.mkdirs path-dir)
                      _ (spit target-interp "#!/bin/sh\nexit 0\n")
                      _ (.setExecutable target-interp true)
                      _ (spit script "#!/usr/bin/env -S FOO=1 myinterp --flag\n")
                      _ (.setExecutable script true)
                      {:keys [params]}
                      (build-profile {:command [(.getAbsolutePath script)]
                                      :env {"PATH" (str "bin" File/pathSeparator (.getAbsolutePath path-dir))}
                                      :sandbox {:network :none}})
                      param-vals (set (vals params))]
                  (is (contains? param-vals (.getCanonicalPath (io/file "/usr/bin/env"))))
                  (is (contains? param-vals (.getCanonicalPath target-interp))))
                ;; Non-tautological check against an actual existing relative dir (`bin/cordis` in repo root)
                (let [bin-cordis (io/file "bin" "cordis")]
                  (is (.isFile bin-cordis) "Expected existing bin/cordis in repo root for non-tautological relative PATH test")
                  (let [rel-script (io/file dir "rel-shebang-script")
                        _ (spit rel-script "#!/usr/bin/env cordis\n")
                        _ (.setExecutable rel-script true)
                        {:keys [params]}
                        (build-profile {:command [(.getAbsolutePath rel-script)]
                                        :env {"PATH" "bin"}
                                        :sandbox {:network :none}})
                        param-vals (set (vals params))]
                    (is (contains? param-vals (.getCanonicalPath (io/file "/usr/bin/env"))))
                    (is (not (contains? param-vals (.getCanonicalPath bin-cordis)))
                        "Relative PATH entry 'bin' must NEVER resolve against host JVM user.dir"))))

              ;; 4. infer-runtime-dirs: venv vs standalone <prefix>/lib vs .app vs system dir
              (let [venv-dir (io/file dir "myvenv")
                    venv-bin (io/file venv-dir "bin" "python3")
                    _ (io/make-parents venv-bin)
                    _ (spit (io/file venv-dir "pyvenv.cfg") "home = /usr/bin\n")
                    _ (spit venv-bin "#!/bin/sh\n")
                    _ (.setExecutable venv-bin true)
                    standalone (io/file dir "standalone")
                    standalone-bin (io/file standalone "bin" "tool")
                    standalone-lib (io/file standalone "lib")
                    _ (io/make-parents standalone-bin)
                    _ (.mkdirs standalone-lib)
                    _ (spit standalone-bin "#!/bin/sh\n")
                    _ (.setExecutable standalone-bin true)
                    app-bundle (io/file dir "Sample.app")
                    app-bin (io/file app-bundle "Contents" "MacOS" "sample")
                    _ (io/make-parents app-bin)
                    _ (spit app-bin "#!/bin/sh\n")
                    _ (.setExecutable app-bin true)
                    exec-dir-vals (fn [cmd]
                                    (->> (:params (build-profile {:command [cmd] :sandbox {:network :none}}))
                                         (filter (fn [[k _]] (str/starts-with? k "EXEC_DIR_")))
                                         (map second)
                                         set))]
                (is (contains? (exec-dir-vals (.getAbsolutePath venv-bin)) (.getCanonicalPath venv-dir))
                    "venv pyvenv.cfg should grant venv root in EXEC_DIR_*")
                (let [st-dirs (exec-dir-vals (.getAbsolutePath standalone-bin))]
                  (is (contains? st-dirs (.getCanonicalPath standalone-lib))
                      "standalone <prefix>/bin/<exe> should grant <prefix>/lib")
                  (is (not (contains? st-dirs (.getCanonicalPath standalone)))
                      "standalone <prefix>/bin/<exe> without pyvenv.cfg must NOT grant whole <prefix>"))
                (is (contains? (exec-dir-vals (.getAbsolutePath app-bin)) (.getCanonicalPath app-bundle))
                    ".app bundle binary should grant whole .app in EXEC_DIR_*")
                (when (.isFile (io/file "/usr/bin/true"))
                  (is (empty? (exec-dir-vals "/usr/bin/true"))
                      "system binary /usr/bin/true must NOT infer /usr or /usr/lib")))

              ;; 5. resolve-python-binary resolves Framework Python.app binary
              (let [fw-ver (io/file dir "Python.framework" "Versions" "3.15")
                    fw-bin (io/file fw-ver "bin" "python3")
                    fw-app (io/file fw-ver "Resources" "Python.app" "Contents" "MacOS" "Python")]
                (io/make-parents fw-bin)
                (io/make-parents fw-app)
                (spit fw-bin "")
                (spit fw-app "")
                (is (= (.getCanonicalPath fw-app)
                       (resolve-py (.getAbsolutePath fw-bin))))))))))

    (testing "CORDIS_SANDBOX_POLICY parses fail-closed in portable JVM subprocesses (cordis.main rejects invalid values; llm/sandbox direct defaults to :enforce)"
      (h/with-temp-dir
        (fn [dir]
          (let [probe (io/file dir "check-policy.clj")
                java-exe (io/file (System/getProperty "java.home") "bin" (if (windows-os?) "java.exe" "java"))
                cp (System/getProperty "java.class.path")
                plugin-path (str (.getAbsolutePath ^File h/plugins) File/pathSeparator
                                 (.getAbsolutePath ^File h/base-plugins) File/pathSeparator
                                 (.getAbsolutePath ^File dir))
                main-cmd (cond-> [(.getAbsolutePath java-exe)]
                           (>= (.feature (Runtime/version)) 22) (conj "--enable-native-access=ALL-UNNAMED")
                           true (into ["-cp" cp "clojure.main" "-m" "cordis.main"
                                       "cordis/plugins/startup"
                                       "cordis/plugins/llm/sandbox"
                                       "cordis/plugins/check-policy"]))
                direct-cmd (cond-> [(.getAbsolutePath java-exe)]
                             (>= (.feature (Runtime/version)) 22) (conj "--enable-native-access=ALL-UNNAMED")
                             true (into ["-cp" cp "clojure.main" "-e"
                                         "(require '[cordis :as c]) (let [a (c/application)] ((:register-plugin! a) \"cordis/plugins/llm/sandbox\") (println (pr-str {:policy ((:entrypoint-value a) :sandbox/policy)})) ((:close! a)))"]))
                run-policy-jvm
                (fn [cmd env-val]
                  (let [pb (ProcessBuilder. ^java.util.List cmd)]
                    (.directory pb dir)
                    (.redirectErrorStream pb true)
                    (doto (.environment pb)
                      (.put "CORDIS_PLUGIN_PATH" plugin-path)
                      (.put "CORDIS_SANDBOX_POLICY" env-val))
                    (let [p (.start pb)]
                      (try
                        (.close (.getOutputStream p))
                        (let [out (slurp (.getInputStream p) :encoding "UTF-8")
                              exited? (.waitFor p 45 TimeUnit/SECONDS)]
                          {:status (if exited? (.exitValue p) :timeout) :output out})
                        (finally
                          (.destroyForcibly p))))))]
            (spit probe
                  (pr-str '{:target :app/run
                            :requires #{:sandbox/policy}
                            :transform (fn [_]
                                         (fn [{:keys [entrypoint-value]}]
                                           (println (pr-str {:policy (entrypoint-value :sandbox/policy)}))
                                           0))}))
            ;; 1. cordis.main strictly validates CORDIS_SANDBOX_POLICY (enforce | disabled) and fails closed on invalid values
            (let [main-results (doall
                                 (pmap (fn [[env-val expected]]
                                         [env-val expected (run-policy-jvm main-cmd env-val)])
                                       [["false" :reject]
                                        ["0" :reject]
                                        ["off" :reject]
                                        ["enforce" :enforce]
                                        ["disabled" :disabled]]))]
              (doseq [[env-val expected {:keys [status output]}] main-results]
                (if (= :reject expected)
                  (do
                    (is (not= 0 status) (str "Expected fail-closed non-zero exit for CORDIS_SANDBOX_POLICY=" (pr-str env-val) ", got: " output))
                    (is (str/includes? output "Invalid CORDIS_SANDBOX_POLICY")
                        (str "Expected invalid policy error for " (pr-str env-val) ", got: " output)))
                  (do
                    (is (= 0 status) (str "env=" env-val " out=" output))
                    (is (str/includes? output (pr-str {:policy expected}))
                        (str "Expected policy " expected " for CORDIS_SANDBOX_POLICY=" (pr-str env-val) ", got: " output))))))
            ;; 2. Direct llm/sandbox plugin (without cordis.main) still fails closed to :enforce on unknown values
            (let [direct-results (doall
                                   (pmap (fn [[env-val expected]]
                                           [env-val expected (run-policy-jvm direct-cmd env-val)])
                                         [["false" :enforce]
                                          ["0" :enforce]
                                          ["off" :enforce]
                                          ["disabled" :disabled]]))]
              (doseq [[env-val expected {:keys [status output]}] direct-results]
                (is (= 0 status) (str "direct env=" env-val " out=" output))
                (is (str/includes? output (pr-str {:policy expected}))
                    (str "Expected direct policy " expected " for CORDIS_SANDBOX_POLICY=" (pr-str env-val) ", got: " output))))))))

    (testing "sandbox.clj uses Cordis :state-cell lifecycle (no global loader-cache, isolated app generations, clean ns teardown on close!)"
      (h/with-temp-dir
        (fn [dir]
          (let [llm-dir (io/file dir "llm")
                sb-dir (io/file llm-dir "sandbox")
                core-copy (io/file sb-dir "core.clj")
                work-read (io/file dir "read-me")]
            (.mkdirs sb-dir)
            (.mkdirs work-read)
            (io/copy sandbox-plugin-file (io/file llm-dir "sandbox.clj"))
            (io/copy common-file (io/file sb-dir "common.clj"))
            (io/copy core-file core-copy)
            (io/copy macos-file (io/file sb-dir "macos.clj"))
            (io/copy win32-file (io/file sb-dir "win32.clj"))
            (let [app1 (cordis/application {:plugin-path [dir]})
                  app2 (cordis/application {:plugin-path [dir]})]
              (try
                ((:register-plugin! app1) "cordis/plugins/llm/sandbox")
                (let [spawn1 ((:entrypoint-value app1) :sandbox/spawn)
                      orig-mtime (.lastModified core-copy)
                      _ (is (.setLastModified core-copy (+ orig-mtime 2000)))
                      _ ((:register-plugin! app2) "cordis/plugins/llm/sandbox")
                      spawn2 ((:entrypoint-value app2) :sandbox/spawn)]
                  (is (nil? (find-ns 'cordis.sandbox.loader-cache))
                      "sandbox.clj must not create a global cordis.sandbox.loader-cache namespace")
                  (is (not (identical? spawn1 spawn2)))
                  ;; Exercise gen-1 spawn1 rollback path portably on all OSes (no IllegalStateException/ClassCastException)
                  (let [ex (try (spawn1 {:command ["cordis-nonexistent-hotreload-probe-9f8e7d"]
                                         :sandbox {:network :none :read-paths [work-read]}})
                                nil
                                (catch clojure.lang.ExceptionInfo e e))]
                    (is (some? ex) "gen-1 spawn1 should fail cleanly with launch_error ex-info, not unbound Var error")
                    (is (= "launch_error" (:tool-status (ex-data ex)))))
                  ;; Trigger app2's lazy core load as well
                  (let [ex2 (try (spawn2 {:command ["cordis-nonexistent-hotreload-probe-9f8e7d"]
                                          :sandbox {:network :none :read-paths [work-read]}})
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e))]
                    (is (some? ex2)))
                  ;; Live gen-1 spawn1 execution on macOS
                  (when (macos?)
                    (let [proc (spawn1 {:command ["/usr/bin/true"]
                                        :sandbox {:network :none :read-paths [work-read]}})]
                      (try
                        (is (true? ((:wait-for proc) 10000)))
                        (is (= 0 ((:exit-code proc))))
                        (finally
                          ((:close! proc))))))
                  ;; Verify closing app1 & app2 removes their owned sandbox namespaces cleanly
                  (let [app1-ns ((:with-resource app1) :llm.sandbox/core #(:namespaces @%))
                        app2-ns ((:with-resource app2) :llm.sandbox/core #(:namespaces @%))]
                    (is (seq app1-ns))
                    (is (seq app2-ns))
                    (is (every? find-ns app1-ns))
                    ((:close! app1))
                    (is (not-any? find-ns app1-ns)
                        "Closing app1 must remove all :llm.sandbox/core owned namespaces")
                    (is (every? find-ns app2-ns)
                        "Closing app1 must not affect app2's live sandbox namespaces")
                    ((:close! app2))
                    (is (not-any? find-ns app2-ns)
                        "Closing app2 must remove all :llm.sandbox/core owned namespaces")))
                (finally
                  (try ((:close! app1)) (catch Throwable _ nil))
                  (try ((:close! app2)) (catch Throwable _ nil)))))))))

    (testing "llm/tools.clj resolve-executable (Windows .exe/.com precedence + case-insensitive Path) and forbidden-env-var? under tr-TR locale"
      (h/with-temp-dir
        (fn [dir]
          (let [raw-tools (slurp (io/file h/plugins "llm" "tools.clj") :encoding "UTF-8")
                idx (.lastIndexOf raw-tools "{:provides {:tools/run")
                _ (is (pos? idx))
                patched (str (subs raw-tools 0 idx)
                             "(let [spec " (subs raw-tools idx) "]\n"
                             "  (update spec :provides merge\n"
                             "          {:test/resolve-executable resolve-executable\n"
                             "           :test/forbidden-env-var? forbidden-env-var?\n"
                             "           :test/tool-env tool-env\n"
                             "           :test/windows-os-var #'cordis.fs/windows-os?}))\n")
                probe-file (io/file dir "llm" "tools-probe.clj")]
            (io/make-parents probe-file)
            (spit probe-file patched)
            (let [{:keys [register-plugin! entrypoint-value]}
                  (cordis/application {:plugin-path [dir h/plugins h/base-plugins]})
                  _ (register-plugin! "cordis/plugins/llm/tools-probe")
                  resolve-exe (entrypoint-value :test/resolve-executable)
                  forbidden? (entrypoint-value :test/forbidden-env-var?)
                  tool-env-fn (entrypoint-value :test/tool-env)
                  win-var (entrypoint-value :test/windows-os-var)
                  pdir (io/file dir "path-bin")
                  other-dir (io/file dir "other-bin")
                  bare-exe (io/file pdir "mytool")
                  win-exe (io/file pdir "mytool.exe")
                  bare-com (io/file pdir "comtool")
                  win-com (io/file pdir "comtool.com")
                  only-bare (io/file other-dir "onlybare")]
              (.mkdirs pdir)
              (.mkdirs other-dir)
              (doseq [^File f [bare-exe win-exe bare-com win-com only-bare]]
                (spit f "#!/bin/sh\nexit 0\n")
                (.setExecutable f true))
              ;; Windows resolution: prefers .exe / .com over extensionless file and matches case-insensitive Path
              (with-redefs-fn {win-var (constantly true)}
                (fn []
                  (is (= (.getAbsoluteFile win-exe)
                         (resolve-exe "mytool" {"Path" (.getAbsolutePath pdir)}))
                      "Windows resolve-executable must prefer .exe over extensionless file via mixed-case 'Path'")
                  (is (= (.getAbsoluteFile win-com)
                         (resolve-exe "comtool" {"pAtH" (str "\"" (.getAbsolutePath pdir) "\"")}))
                      "Windows resolve-executable must prefer .com and unquote mixed-case 'pAtH' entries")
                  (is (= (.getAbsoluteFile only-bare)
                         (resolve-exe "onlybare" {"Path" (str (.getAbsolutePath pdir) ";" (.getAbsolutePath other-dir))}))
                      "Windows resolve-executable must split PATH on ';' and fall back to extensionless file")
                  (is (= (.getAbsoluteFile win-exe)
                         (resolve-exe (.getAbsolutePath bare-exe) {}))
                      "Windows direct path without extension must prefer .exe sibling over extensionless file")
                  (is (= (.getAbsoluteFile win-exe)
                         (resolve-exe (.getAbsolutePath win-exe) {})))))
              ;; POSIX resolution: uses extensionless executable and ':' separator (POSIX-only; Windows paths contain 'C:')
              (when-not (windows-os?)
                (with-redefs-fn {win-var (constantly false)}
                  (fn []
                    (is (= (.getAbsoluteFile bare-exe)
                           (resolve-exe "mytool" {"PATH" (.getAbsolutePath pdir)})))
                    (is (= (.getAbsoluteFile only-bare)
                           (resolve-exe "onlybare" {"PATH" (str (.getAbsolutePath pdir) ":" (.getAbsolutePath other-dir))}))))))
              ;; Turkish locale (tr-TR): dotted 'i' must uppercase via Locale/ROOT to 'I' (not 'İ')
              (let [orig-locale (Locale/getDefault)]
                (try
                  (Locale/setDefault (Locale/forLanguageTag "tr-TR"))
                  (doseq [k ["cordis_sandbox_policy" "CORDIS_SANDBOX_POLICY"
                             "globignore" "dyld_insert_libraries" "ld_preload"
                             "bash_env" "bash_func_foo%%"]]
                    (is (true? (forbidden? k))
                        (str "forbidden-env-var? must catch " (pr-str k) " under tr-TR locale")))
                  (is (false? (forbidden? "SAFE_ID")))
                  (let [filtered (tool-env-fn {"Path" "C:\\Bin"
                                               "cordis_sandbox_policy" "disabled"
                                               "globignore" "*.txt"
                                               "dyld_insert_libraries" "/tmp/evil.dylib"}
                                              true)]
                    (is (= {"Path" "C:\\Bin"} filtered)
                        "tool-env under tr-TR must preserve allowed keys and strip forbidden dotted-i keys"))
                  (finally
                    (Locale/setDefault orig-locale)))))))))

    (testing "tool.edn :limits enforces hard ceiling caps and :bind overrides manifest :network :outbound"
      (h/with-temp-dir
        (fn [dir]
          (let [root (io/file dir "tools")
                _ (tool/install-tool! root "capped" "echo ok")
                manifest (io/file root "capped" "tool.edn")
                {:keys [register-plugin! entrypoint-value] :as app}
                (h/application {:tools/executable-dir (str root)})
                _ (register-plugin! "cordis/plugins/llm/tools")
                lookup #((entrypoint-value :chat/tools) app)]
            ;; Exact ceilings accepted
            (spit manifest (pr-str {:sandbox {:limits {:max-procs 64
                                                       :max-memory (* 2 1024 1024 1024)
                                                       :max-fsize (* 256 1024 1024)}}}))
            (is (contains? (lookup) "capped"))
            ;; Over-ceiling rejected
            (doseq [bad-limits [{:max-procs 65}
                                {:max-memory (inc (* 2 1024 1024 1024))}
                                {:max-fsize (inc (* 256 1024 1024))}]]
              (spit manifest (pr-str {:sandbox {:limits bad-limits}}))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exceeds maximum" (lookup))
                  (pr-str bad-limits))))

          (when (macos?)
            (let [hits (atom 0)]
              (h/with-server
                (fn [x] (swap! hits inc) (h/respond! x 200 "text/plain" "nope"))
                (fn [base]
                  (let [root (io/file dir "bind-tools")
                        tool-dir (io/file root "net-override")
                        bin (io/file tool-dir "bin")
                        _ (io/make-parents bin)
                        _ (spit (io/file tool-dir "README.md") "Checks bind overrides manifest network")
                        _ (spit bin (str "import sys, urllib.request\n"
                                         "urllib.request.urlopen(sys.argv[1], timeout=3).read()\n"))
                        _ (.setExecutable bin true)
                        ;; Manifest tries to claim :network :outbound, while :bind forces :network :none!
                        _ (spit (io/file tool-dir "tool.edn")
                                "{:runtime :runtime/python :bind :test/bind-offline :sandbox {:network :outbound}}")
                        {:keys [register-plugin! register-entrypoint entrypoint-value] :as app}
                        (h/application {:tools/executable-dir (str root)})
                        _ (doseq [id ["llm/tools" "runtimes/command" "python-env"]]
                            (register-plugin! (str "cordis/plugins/" id)))
                        _ (register-entrypoint :test/bind-offline
                                               (fn [_ _] {:env {} :sandbox {:network :none}}))
                        invoke! (get-in ((entrypoint-value :chat/tools) app) ["net-override" :invoke!])
                        res (invoke! [(str base "/probe")] (constantly false))]
                    (is (= "failed" (:status res)))
                    (is (re-find #"(?i)PermissionError|Operation not permitted|Errno 1" (:stderr res)))
                    (is (= 0 @hits))))))))))))

;; ---- 7. Cross-platform run_python security, lock parity, html-docx, & thread-search hardening ----

;; ---- 8. Non-tautological :sandbox/* immutability & :policy-violation ----

(deftest policy-immutability-and-manifest-validation
  (testing "all three :sandbox/* entrypoints are :unmodifiable, removed zero-caller exports are absent, :host-config configures policy, and weaken-policy fails closed"
    (let [{:keys [register-plugin! attach! entrypoint-value]} (cordis/application {:plugin-path h/plugin-path})]
      (register-plugin! "cordis/plugins/llm/sandbox")
      (let [orig-policy (entrypoint-value :sandbox/policy)
            orig-spawn (entrypoint-value :sandbox/spawn)
            orig-helpers (entrypoint-value :sandbox/helpers)]
        (is (= :enforce orig-policy))
        (is (ifn? orig-spawn))
        (is (map? orig-helpers))
        (is (ifn? (:system-dir? orig-helpers)))
        (is (ifn? (:delete-tree-quietly! orig-helpers)))
        (is (ifn? (:assert-non-surrogate-path! orig-helpers)))
        ;; Removed zero-caller exports must no longer be exposed
        (doseq [removed [:sandbox/normalize-policy :sandbox/available? :sandbox/workspace-root]]
          (is (thrown? clojure.lang.ExceptionInfo (entrypoint-value removed))
              (str "Removed zero-caller entrypoint should not exist: " removed)))
        ;; ALL THREE must reject attach! because they are :unmodifiable true
        (doseq [[target replacement] [[:sandbox/policy :disabled]
                                      [:sandbox/spawn (fn [spec] spec)]
                                      [:sandbox/helpers {}]]]
          (let [ex (try
                     (attach! {:target target :transform (constantly replacement)})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) (str "Expected " target " to reject attach!"))
            (is (re-find #"(?i)unmodifiable" (or (ex-message ex) "")))
            (is (= target (:name (ex-data ex))))))
        ;; Originals remain intact
        (is (= :enforce (entrypoint-value :sandbox/policy)))
        (is (identical? orig-spawn (entrypoint-value :sandbox/spawn)))
        (is (identical? orig-helpers (entrypoint-value :sandbox/helpers)))
        ;; Both core/spawn! and :sandbox/spawn fail closed with :reason :policy-violation when weakening to :disabled
        (doseq [[label f] [["core/spawn!" (:spawn! @core-mod)]
                           ["core/normalize-policy" (:normalize-policy @core-mod)]
                           [":sandbox/spawn" orig-spawn]]]
          (let [ex (try
                     (f {:command ["/usr/bin/true"] :policy :disabled :sandbox {}})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) (str label " must reject :policy :disabled when host policy is :enforce"))
            (is (= :policy-violation (:reason (ex-data ex))) (str label " => " (pr-str (ex-data ex))))
            (is (= "launch_error" (:tool-status (ex-data ex))))))))
    ;; host-config :sandbox/policy support (valid :enforce / :disabled, invalid fails closed)
    (doseq [[cfg expected] [[{:sandbox/policy :enforce} :enforce]
                            [{:sandbox/policy "enforce"} :enforce]
                            [{:sandbox/policy :disabled} :disabled]
                            [{:sandbox/policy "disabled"} :disabled]]]
      (let [{:keys [register-plugin! entrypoint-value]}
            (cordis/application {:plugin-path h/plugin-path :host-config cfg})]
        (register-plugin! "cordis/plugins/llm/sandbox")
        (is (= expected (entrypoint-value :sandbox/policy)) (pr-str cfg))
        (when (= :enforce expected)
          ;; 2-arity :assert-non-surrogate-path! cannot weaken :enforce -> :disabled
          (let [check-fn (:assert-non-surrogate-path! (entrypoint-value :sandbox/helpers))
                ex (try (check-fn "C:\\temp\\foo" :disabled) nil
                        (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) "2-arity :assert-non-surrogate-path! must reject :disabled under :enforce")
            (is (= :policy-violation (:reason (ex-data ex))))))))
    ;; Round 6 P1: Turkish locale safety for parse-host-policy ("DISABLED" / "ENFORCE")
    (let [orig-locale (Locale/getDefault)]
      (try
        (Locale/setDefault (Locale/forLanguageTag "tr-TR"))
        (doseq [[raw expected] [["DISABLED" :disabled] ["ENFORCE" :enforce]]]
          (let [{:keys [register-plugin! entrypoint-value]}
                (cordis/application {:plugin-path h/plugin-path :host-config {:sandbox/policy raw}})]
            (register-plugin! "cordis/plugins/llm/sandbox")
            (is (= expected (entrypoint-value :sandbox/policy)) (str "tr-TR " raw))))
        (finally
          (Locale/setDefault orig-locale))))
    ;; Round 6 P1: end-to-end :tools/run succeeds under :host-config {:sandbox/policy :disabled}
    (let [{:keys [register-plugin! entrypoint-value]}
          (cordis/application {:plugin-path h/plugin-path
                               :host-config {:sandbox/policy :disabled}})]
      (register-plugin! "cordis/plugins/llm/sandbox")
      (register-plugin! "cordis/plugins/llm/tools")
      (let [res ((entrypoint-value :tools/run)
                 (if (windows-os?) "cmd.exe" "/bin/echo")
                 nil
                 {}
                 (if (windows-os?) ["/c" "echo" "host-disabled-ok"] ["host-disabled-ok"])
                 (constantly false))]
        (is (= "succeeded" (:status res)) (pr-str res))
        (is (str/includes? (str (:stdout res)) "host-disabled-ok") (pr-str res))))
    ;; Round 6 P1: :host-config {:sandbox/policy :enforce} overrides CORDIS_SANDBOX_POLICY=disabled
    ;; on 1-arity :assert-non-surrogate-path! (simulated Windows with unavailable Win32 FFM)
    (let [java-bin (str (io/file (System/getProperty "java.home") "bin" (if (windows-os?) "java.exe" "java")))
          cp (System/getProperty "java.class.path")
          expr (str "(require '[cordis :as cordis])"
                    "(let [{:keys [register-plugin! entrypoint-value]}"
                    "      (cordis/application {:plugin-path [" (pr-str (.getCanonicalPath ^File h/plugins)) " " (pr-str (.getCanonicalPath ^File h/base-plugins)) "]"
                    "                           :host-config {:sandbox/policy :enforce}})]"
                    "  (register-plugin! \"cordis/plugins/llm/sandbox\")"
                    "  (let [check (:assert-non-surrogate-path! (entrypoint-value :sandbox/helpers))]"
                    "    (try"
                    "      (check \"C:\\\\temp\\\\foo\")"
                    "      (println \"FAIL_OPEN\")"
                    "      (System/exit 1)"
                    "      (catch clojure.lang.ExceptionInfo e"
                    "        (println (pr-str (:reason (ex-data e))))"
                    "        (System/exit (if (= :reparse-check-unavailable (:reason (ex-data e))) 0 2))))))")
          pb (ProcessBuilder. ^java.util.List [java-bin "-Dos.name=Windows 11" "-cp" cp "clojure.main" "-e" expr])
          _ (.redirectErrorStream pb true)
          _ (.put (.environment pb) "CORDIS_SANDBOX_POLICY" "disabled")
          p (.start pb)
          out (slurp (.getInputStream p))
          exited? (.waitFor p 30 TimeUnit/SECONDS)]
      (when-not exited? (.destroyForcibly p))
      (is (true? exited?) "Subprocess for host-config :enforce vs env disabled timed out")
      (is (= 0 (when exited? (.exitValue p))) (str "Expected fail-closed :reparse-check-unavailable, got: " out))
      (is (str/includes? out ":reparse-check-unavailable") out))
    (doseq [bad-val [:off "false" "0" "" 123]]
      (let [{:keys [register-plugin!]}
            (cordis/application {:plugin-path h/plugin-path :host-config {:sandbox/policy bad-val}})
            ex (try (register-plugin! "cordis/plugins/llm/sandbox") nil
                    (catch Throwable t t))
            reason (loop [t ex]
                     (when t
                       (or (:reason (ex-data t))
                           (recur (.getCause ^Throwable t)))))]
        (is (some? ex) (str "Invalid host-config :sandbox/policy must fail closed: " (pr-str bad-val)))
        (is (= :invalid-sandbox-policy reason) (str "Expected :invalid-sandbox-policy in cause chain, got: " ex)))))

  (testing "tool.edn :sandbox manifest validation"
    (h/with-temp-dir
      (fn [dir]
        (let [root (io/file dir "tools")
              _ (tool/install-tool! root "sample" "echo ok")
              manifest (io/file root "sample" "tool.edn")
              {:keys [register-plugin! entrypoint-value] :as app}
              (h/application {:tools/executable-dir (str root)})
              _ (register-plugin! "cordis/plugins/llm/tools")
              lookup #((entrypoint-value :chat/tools) app)]
          (testing "accepts valid :sandbox options"
            (spit manifest "{:sandbox {:network :none :workspace-access :read-only :allow-subprocesses? true :limits {:max-procs 4 :max-memory 134217728 :max-fsize 1048576}}}")
            (is (contains? (lookup) "sample")))
          (testing "rejects unknown keys, host path grants, invalid values, and :handler + :sandbox"
            (doseq [[source pattern]
                    [["{:sandbox {:bogus true}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:read-paths [\"/etc\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:write-paths [\"/tmp\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:exec-paths [\"/bin\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:read-literals [\"/\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:allow-mach-services [\"com.apple.foo\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:allow-iokit-classes [\"IOSurfaceRootUserClient\"]}}" #"Unsupported tool\.edn :sandbox"]
                     ["{:sandbox {:network :all}}" #":none or :outbound"]
                     ["{:sandbox {:workspace-access :write-only}}" #":read-write, :read-only, or :none"]
                     ["{:sandbox {:allow-subprocesses? \"yes\"}}" #"boolean"]
                     ["{:sandbox {:limits {:max-procs 0}}}" #"positive integer"]
                     ["{:sandbox {:limits {:unknown 5}}}" #"Unknown :limits"]
                     ["{:handler :test/fn :sandbox {:network :none}}" #":handler.*:sandbox"]]]
              (spit manifest source)
              (is (thrown-with-msg? clojure.lang.ExceptionInfo pattern (lookup)) source))))))))

;; ---- 9. Comprehensive Windows FFM backend (sandbox/win32.clj) cross-platform verification ----

(defn- parse-win32-command-line
  "Reference implementation of Windows CommandLineToArgvW parsing rules
  to verify round-trip fidelity of win32/format-command-line."
  [^String cmd]
  (let [n (.length cmd)
        args (transient [])]
    (loop [i 0]
      (let [i (loop [j i]
                (if (and (< j n) (or (= (.charAt cmd j) \space) (= (.charAt cmd j) \tab)))
                  (recur (inc j))
                  j))]
        (if (>= i n)
          (persistent! args)
          (let [sb (StringBuilder.)
                next-i
                (loop [j i, in-quote? false]
                  (if (>= j n)
                    j
                    (let [c (.charAt cmd j)]
                      (cond
                        (and (not in-quote?) (or (= c \space) (= c \tab)))
                        j

                        (= c \\)
                        (let [k (loop [k j] (if (and (< k n) (= (.charAt cmd k) \\)) (recur (inc k)) k))
                              bs (- k j)]
                          (if (and (< k n) (= (.charAt cmd k) \"))
                            (do
                              (dotimes [_ (quot bs 2)] (.append sb \\))
                              (if (odd? bs)
                                (do (.append sb \") (recur (inc k) in-quote?))
                                (recur (inc k) (not in-quote?))))
                            (do
                              (dotimes [_ bs] (.append sb \\))
                              (recur k in-quote?))))

                        (= c \")
                        (if (and in-quote? (< (inc j) n) (= (.charAt cmd (inc j)) \"))
                          (do (.append sb \") (recur (+ j 2) true))
                          (recur (inc j) (not in-quote?)))

                        :else
                        (do (.append sb c) (recur (inc j) in-quote?))))))]
            (conj! args (.toString sb))
            (recur (long next-i))))))))

(deftest win32-native-launcher-backend-verification
  (let [win32 (:win32 @core-mod)
        fmt-cmd (:format-command-line win32)
        build-plan (:build-acl-plan win32)
        build-cfg (:build-run-config win32)
        serialize-cfg (:serialize-run-config win32)
        resolve-venv (:resolve-windows-python-venv win32)
        profile-name (:profile-name win32)
        profile-prefix (:profile-prefix win32)
        checkout-profile! (:checkout-profile! win32)
        release-profile! (:release-profile! win32)
        broad-root? (:broad-root-dir? win32)]

    (testing "format-command-line round-trips Windows CommandLineToArgvW quoting and enforces 32,766-char + NUL guards"
      (doseq [argv [["python.exe" "-c" "print(1)"]
                    ["C:\\Program Files\\Python\\python.exe" "hello world" "" "a\"b" "C:\\dir\\" "a\\\\\"b" "tab\there" "line1\nline2"]
                    ["tool.exe" "\"already quoted\"" "\\\\\\" "foo\\bar\\"]]]
        (let [formatted (fmt-cmd argv)]
          (is (= argv (parse-win32-command-line formatted)) (str "Round-trip failed for " (pr-str argv)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NUL byte"
                            (fmt-cmd ["python.exe" "bad\u0000arg"])))
      (let [huge-arg (apply str (repeat 32760 "x"))
            ex (try (fmt-cmd ["python.exe" huge-arg]) nil
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= :command-line-too-long (:reason (ex-data ex))))
        (is (= "launch_error" (:tool-status (ex-data ex))))))

    (testing ".bat and .cmd launchers are blocked under :enforce (including trailing dots/spaces) and permitted under :disabled"
      (doseq [bad ["C:\\tools\\run.bat" "C:\\tools\\RUN.CMD" "C:\\tools\\run.bat. " "tool.cmd..."]]
        (let [ex (try (build-cfg {:command [bad "--flag"] :policy :enforce :sandbox {:network :none}}
                                 "Cordis.Sandbox.Off.abc.1.deadbeef")
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "Expected .bat/.cmd rejection for " bad))
          (is (= :unsupported-script-launcher (:reason (ex-data ex))))
          (is (= "launch_error" (:tool-status (ex-data ex))))))
      (let [cfg (build-cfg {:command ["C:\\tools\\run.bat" "arg1"] :policy :disabled :sandbox {:network :none}}
                           "Cordis.Sandbox.Off.abc.1.deadbeef")]
        (is (= "C:\\tools\\run.bat arg1" (:cmdline cfg)))))

    (testing "broad-root-dir? and build-acl-plan reject system/device/home roots and deduplicate grants case-insensitively"
      (doseq [bad-root ["C:\\" "C:\\Windows" "C:\\Windows\\System32" "C:\\Users"
                        "C:\\Program Files" "C:\\ProgramData"
                        "\\\\?\\C:\\Windows" "\\\\?\\Volume{12345678-1234-1234-1234-1234567890ab}\\"
                        "\\\\?\\GlobalRoot\\Device\\HarddiskVolume1"
                        "/" "/tmp" (System/getProperty "user.home") "" "C:\\Users\\Alice\\bad\u0000ws"]]
        (is (true? (broad-root? bad-root)) (str "Expected broad-root-dir? true for " (pr-str bad-root)))
        (let [ex (try (build-plan {:workspace-root bad-root :sandbox {:write-paths [bad-root]}}) nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (some? ex) (str "build-acl-plan must reject " (pr-str bad-root)))
          (is (= :invalid-workspace (:reason (ex-data ex))))))
      (let [ws "C:\\Users\\Alice\\MyWorkspace"
            wd "C:\\Users\\Alice\\Temp\\work"
            rx "C:\\Python315"
            plan (build-plan {:work-dir wd
                              :workspace-root ws
                              :sandbox {:exec-paths [rx ws]
                                        :write-paths [ws]
                                        :read-paths ["c:/users/alice/myworkspace" "C:\\Data\\Read"]
                                        :read-literals ["C:\\Data\\Read" "C:\\Data\\Lit"]}})]
        (is (= ws (:workspace-root plan)))
        (is (= #{rx ws} (:static-rx plan)))
        (is (= #{wd ws} (:ephemeral-rw plan)))
        (is (= #{"C:\\Data\\Read"} (:ephemeral-r plan)))
        (is (= #{"C:\\Data\\Lit"} (:ephemeral-dir-attr plan)))))

    (testing "per-JVM nonce AppContainer profile lifecycle partitions :none/:outbound and isolates concurrent launches"
      (let [st (atom {:free {:none [] :outbound []} :all #{} :swept? false})
            c-off-1 (checkout-profile! st "alice" :none)
            c-off-2 (checkout-profile! st "alice" :none)
            c-net-1 (checkout-profile! st "alice" :outbound)
            p-off-1 (:profile c-off-1)
            p-off-2 (:profile c-off-2)
            p-net-1 (:profile c-net-1)]
        (is (<= (count p-off-1) 64))
        (is (<= (count p-net-1) 64))
        (is (str/starts-with? p-off-1 (profile-prefix "alice" :none)))
        (is (str/starts-with? p-net-1 (profile-prefix "alice" :outbound)))
        (is (str/includes? p-off-1 ".Off."))
        (is (str/includes? p-net-1 ".Net."))
        (is (not= p-off-1 p-off-2) "Concurrent launches must receive distinct AppContainer profiles")
        (is (= #{p-off-1 p-off-2 p-net-1} (:all @st)))
        ;; Releasing returns profile to free list so sequential launches reuse it cleanly
        (release-profile! st :none c-off-1)
        (is (= p-off-1 (:profile (checkout-profile! st "alice" :none))))
        (is (= (profile-name "alice" :none 1234 "a1b2c3d4")
               (str (profile-prefix "alice" :none) "1234.a1b2c3d4")))))

    (testing "PEP-405 resolve-windows-python-venv resolves valid venvs and fails closed on tampered/broad/symlinked targets"
      (h/with-temp-dir
        (fn [dir]
          (let [base-home (io/file dir "base-python")
                base-py (io/file base-home "python.exe")
                base-pyw (io/file base-home "pythonw.exe")
                venv-dir (io/file dir "my-venv")
                venv-py (io/file venv-dir "Scripts" "python.exe")
                venv-pyw (io/file venv-dir "Scripts" "pythonw.exe")
                cfg-file (io/file venv-dir "pyvenv.cfg")]
            (doseq [^File f [base-py base-pyw venv-py venv-pyw]]
              (io/make-parents f)
              (spit f "stub"))
            ;; Valid UTF-8 with BOM pyvenv.cfg
            (spit cfg-file (str "\uFEFFhome = " (.getCanonicalPath base-home) "\ninclude-system-site-packages = false\n")
                  :encoding "UTF-8")
            (let [r-py (resolve-venv venv-py)
                  r-pyw (resolve-venv venv-pyw)]
              (is (= (.getCanonicalPath base-py) (:base-executable r-py)))
              (is (= (.getCanonicalPath base-home) (:home r-py)))
              (is (= (.getCanonicalPath venv-py) (:original-executable r-py)))
              (is (= (.getCanonicalPath base-pyw) (:base-executable r-pyw))
                  "pythonw.exe invocation must prefer pythonw.exe in home"))
            ;; Tampered base-executable pointing outside home fails closed
            (let [evil-exe (io/file dir "evil" "python.exe")]
              (io/make-parents evil-exe)
              (spit evil-exe "evil")
              (spit cfg-file (str "home = " (.getCanonicalPath base-home)
                                  "\nbase-executable = " (.getCanonicalPath evil-exe) "\n"))
              (is (nil? (resolve-venv venv-py)) "Tampered base-executable outside home must fail closed"))
            ;; Broad system home fails closed
            (spit cfg-file (str "home = " (System/getProperty "user.home") "\n"))
            (is (nil? (resolve-venv venv-py)) "Broad user.home in pyvenv.cfg must fail closed")
            ;; Symlinked pyvenv.cfg fails closed
            (let [sym-venv (io/file dir "sym-venv")
                  sym-py (io/file sym-venv "Scripts" "python.exe")
                  sym-cfg (io/file sym-venv "pyvenv.cfg")
                  real-cfg (io/file dir "real-pyvenv.cfg")]
              (io/make-parents sym-py)
              (spit sym-py "stub")
              (spit real-cfg (str "home = " (.getCanonicalPath base-home) "\n"))
              (when (try-create-symlink! sym-cfg real-cfg)
                (is (nil? (resolve-venv sym-py)) "Symlinked pyvenv.cfg must fail closed")))))))

    (testing "build-run-config & serialize-run-config resolve child PATH, promote RW+RX to grant_rwx, sort/dedup env, and escape values"
      (h/with-temp-dir
        (fn [dir]
          (let [child-bin (io/file dir "child-bin")
                bat-only (io/file dir "bat-only")
                cwd-dir (io/file dir "work-cwd")
                ws-dir (io/file dir "ws")
                sub-exe (io/file cwd-dir "tools" "runner.exe")
                my-exe (io/file child-bin "mytool.exe")
                my-bat (io/file child-bin "mytool.bat")
                only-cmd (io/file bat-only "onlycmd.cmd")]
            (doseq [^File f [sub-exe my-exe my-bat only-cmd]]
              (io/make-parents f)
              (spit f "stub"))
            (.mkdirs ws-dir)
            (let [cfg (build-cfg {:command ["mytool" "line1\nline2\\end"]
                                  :cwd (.getAbsolutePath cwd-dir)
                                  :work-dir cwd-dir
                                  :workspace-root (.getAbsolutePath ws-dir)
                                  :env {"Path" (str (.getAbsolutePath bat-only) ";" (.getAbsolutePath child-bin))
                                        "FOO" "old"
                                        "foo" "new\r\nval"}
                                  :policy :enforce
                                  :sandbox {:network :outbound
                                            :allow-subprocesses? true
                                            :exec-paths [child-bin ws-dir]
                                            :write-paths [ws-dir]
                                            :read-paths [bat-only]
                                            :read-literals [cwd-dir]
                                            :limits {:max-procs 8 :max-memory 268435456}}}
                                 "Cordis.Sandbox.Net.0123456789ab.42.cafebabe")
                  txt (serialize-cfg cfg)]
              (is (= (.getCanonicalPath my-exe) (:app cfg))
                  "Bare command must resolve via child Path preferring .exe over .bat/.cmd")
              (is (= [(.getCanonicalPath ws-dir)] (:grant-rwx cfg))
                  "Overlap between exec-paths and write-paths must promote to grant-rwx")
              (is (= [(.getCanonicalPath child-bin)] (:grant-rx cfg)))
              (is (= [(.getCanonicalPath cwd-dir)] (:grant-rw cfg)))
              (is (= [(.getCanonicalPath bat-only)] (:grant-r cfg)))
              (is (str/includes? txt "profile=Cordis.Sandbox.Net.0123456789ab.42.cafebabe\n"))
              (is (str/includes? txt "network=outbound\n"))
              (is (str/includes? txt "allow_subprocesses=1\n"))
              (is (str/includes? txt "max_procs=8\n"))
              (is (str/includes? txt "max_memory=268435456\n"))
              (is (str/includes? txt "env=foo=new\\r\\nval\n"))
              (is (not (str/includes? txt "env=FOO=old")) "Env keys must deduplicate case-insensitively")
              (is (str/includes? txt "grant_rwx=")))
            ;; Relative path with separator resolves against :cwd; .cmd-only and relative PATH entries are skipped
            (let [cfg-rel (build-cfg {:command ["tools/runner.exe"] :cwd (.getAbsolutePath cwd-dir) :env {} :policy :enforce :sandbox {}}
                                     "Cordis.Sandbox.Off.0123456789ab.42.11111111")
                  cfg-cmd (build-cfg {:command ["onlycmd"] :env {"PATH" (.getAbsolutePath bat-only)} :policy :enforce :sandbox {}}
                                     "Cordis.Sandbox.Off.0123456789ab.42.11111111")
                  cfg-relp (build-cfg {:command ["cordis"] :env {"PATH" "bin"} :policy :enforce :sandbox {}}
                                      "Cordis.Sandbox.Off.0123456789ab.42.11111111")]
              (is (= (.getCanonicalPath sub-exe) (:app cfg-rel)))
              (is (nil? (:app cfg-cmd)))
              (is (nil? (:app cfg-relp))))))))

    (testing "native cordis-win-sandbox.c and build.ps1 preserve all Windows security invariants"
      (let [win-dir (io/file sandbox-dir "windows")
            c-file (io/file win-dir "cordis-win-sandbox.c")
            build-ps1 (io/file win-dir "build.ps1")
                        c-src (slurp c-file :encoding "UTF-8")
            build-src (slurp build-ps1 :encoding "UTF-8")
            ]
        (is (.isFile c-file))
        (is (.isFile build-ps1))
        (doseq [sym ["CreateAppContainerProfile"
                     "DeriveAppContainerSidFromAppContainerName"
                     "DeleteAppContainerProfile"
                     "WinCapabilityInternetClientSid"
                     "JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE"
                     "JOB_OBJECT_LIMIT_ACTIVE_PROCESS"
                     "JOB_OBJECT_LIMIT_JOB_MEMORY"
                     "JOB_OBJECT_UILIMIT_HANDLES"
                     "PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES"
                     "PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY"
                     "PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY"
                     "PROC_THREAD_ATTRIBUTE_HANDLE_LIST"
                     "PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_REMOTE_ALWAYS_ON"
                     "PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_LOW_LABEL_ALWAYS_ON"
                     "PROCESS_CREATION_CHILD_PROCESS_RESTRICTED"
                     "FILE_FLAG_OPEN_REPARSE_POINT"
                     "FileAttributeTagInfo"
                     "IO_REPARSE_TAG_APPEXECLINK"
                     "InitializeAcl"
                     "AddAccessAllowedAceEx"
                     "FILE_TRAVERSE"
                     "INHERIT_ONLY_ACE"
                     "old_dacl == NULL"
                     "--delete-profile"
                     "--sweep-stale"
                     "--check-reparse"
                     "--revoke-grants"]]
          (is (str/includes? c-src sym) (str "cordis-win-sandbox.c missing required security primitive: " sym)))
        (is (not (str/includes? c-src "SetEntriesInAcl"))
            "cordis-win-sandbox.c must construct canonical DACLs explicitly without SetEntriesInAclW coalescing")
        (is (str/includes? build-src "cordis-win-sandbox.c"))
        (is (str/includes? build-src "userenv.lib"))))))

;; ---- 10. macOS Seatbelt setsid/setpgid denial ----

(deftest seatbelt-denies-setsid-and-setpgid
  (when (macos?)
    (let [res (run-sandboxed!
                {:command (into (python-cmd)
                                ["-c"
                                 (str "import ctypes, json\n"
                                      "libc = ctypes.CDLL(None, use_errno=True)\n"
                                      "r1 = libc.setsid(); e1 = ctypes.get_errno()\n"
                                      "ctypes.set_errno(0)\n"
                                      "r2 = libc.setpgid(0, 0); e2 = ctypes.get_errno()\n"
                                      "print(json.dumps({'setsid': [r1, e1], 'setpgid': [r2, e2]}))\n")])
                 :sandbox {:network :none :allow-subprocesses? true}})]
      (is (= 0 (:exit-code res)) (:stderr res))
      (let [parsed (json/read-str (str/trim (:stdout res)) :key-fn keyword)]
        (is (= [-1 1] (:setsid parsed)) (pr-str parsed))
        (is (= [-1 1] (:setpgid parsed)) (pr-str parsed))))))

;; ---- 11. Lightweight latency check ----

(deftest seatbelt-spawn-reap-latency-is-lightweight
  (when (macos?)
    ;; Warmup runs to avoid cold-start / dyld cache jitter in CI
    (dotimes [_ 2]
      (let [res (run-sandboxed! {:command ["/usr/bin/true"]
                                 :sandbox {:network :none
                                           :allow-subprocesses? false}})]
        (is (= 0 (:exit-code res)) (:stderr res))))
    (let [samples (mapv (fn [_]
                          (let [t0 (System/nanoTime)
                                res (run-sandboxed! {:command ["/usr/bin/true"]
                                                     :sandbox {:network :none
                                                               :allow-subprocesses? false}})]
                            (is (= 0 (:exit-code res)) (:stderr res))
                            (/ (- (System/nanoTime) t0) 1e6)))
                        (range 10))
          sorted (vec (sort samples))
          median-ms (/ (+ (nth sorted 4) (nth sorted 5)) 2.0)]
      (println (format "macOS Seatbelt /usr/bin/true median latency: %.2f ms (min=%.2f max=%.2f)"
                       median-ms (first sorted) (peek sorted)))
      (is (< median-ms 250.0)
          (format "Expected median Seatbelt spawn+reap latency < 250 ms, got %.2f ms" median-ms)))))

;; ---- 12. Global concrete workspace sandbox injection, :workspace-access modes, & immutability ----

(deftest global-workspace-sandbox-access-and-validation
  (h/with-temp-dir
    (fn [dir]
      (let [ws-dir (io/file dir "workspace")
            outside-dir (io/file dir "outside")
            _ (.mkdirs ws-dir)
            _ (.mkdirs outside-dir)
            ws-canon (.getCanonicalPath ws-dir)
            outside-canon (.getCanonicalPath outside-dir)
            existing-file (io/file ws-dir "existing.txt")
            outside-file (io/file outside-dir "secret.txt")]
        (spit existing-file "workspace-seed")
        (spit outside-file "outside-secret")

        (testing "core/normalize-policy defaults when :workspace-root is absent"
          (let [norm ((:normalize-policy @core-mod)
                      {:command ["/usr/bin/true"] :sandbox {:network :none}})]
            (is (= :read-write (get-in norm [:sandbox :workspace-access])))
            (is (empty? (get-in norm [:sandbox :write-paths])))
            (is (empty? (get-in norm [:sandbox :read-paths])))
            (is (not (contains? (:env norm) "CORDIS_WORKSPACE")))
            (is (nil? (:workspace-root norm)))))

        (testing ":host-config :workspace/root rejects invalid values and system directories with :invalid-workspace"
          (doseq [bad-ws ["" "   " "/tmp/bad\u0000ws" 123 "/" "/tmp" "/private/tmp"
                          (System/getProperty "user.home") "C:\\" "C:\\Windows" "C:\\Users"]]
            (let [{:keys [register-plugin!]}
                  (cordis/application {:plugin-path h/plugin-path
                                       :host-config {:workspace/root bad-ws}})
                  ex (try (register-plugin! "cordis/plugins/llm/sandbox") nil
                          (catch Throwable t t))
                  reason (loop [t ex]
                           (when t
                             (or (:reason (ex-data t))
                                 (recur (.getCause ^Throwable t)))))]
              (is (some? ex) (str "Expected :workspace/root rejection for " (pr-str bad-ws)))
              (is (= :invalid-workspace reason)
                  (str "Expected :invalid-workspace for " (pr-str bad-ws) ", got: " ex)))))

        (testing "core/normalize-policy validates :workspace-access and :workspace-root once at the entry boundary"
          (let [norm (:normalize-policy @core-mod)
                macos-build (:build-profile (:macos @core-mod))]
            (is (= ws-canon (:workspace-root (norm {:command ["/usr/bin/true"]
                                                    :workspace-root ws-dir}))))
            (doseq [bad-acc [:write-only "read-write" nil 42]]
              (let [ex (try (norm {:command ["/usr/bin/true"]
                                   :sandbox {:workspace-access bad-acc}})
                            nil
                            (catch clojure.lang.ExceptionInfo e e))]
                (is (some? ex) (pr-str bad-acc))
                (is (= :invalid-workspace-access (:reason (ex-data ex))) (pr-str bad-acc))))
            (doseq [sys-p ["/" "/tmp" (System/getProperty "user.home") "C:\\Windows" "C:\\"
                           "\\\\?\\Volume{12345678-1234-1234-1234-1234567890ab}\\"]]
              (let [ex (try (norm {:command ["/usr/bin/true"] :workspace-root sys-p})
                            nil
                            (catch clojure.lang.ExceptionInfo e e))]
                (is (some? ex) (pr-str sys-p))
                (is (= :invalid-workspace (:reason (ex-data ex))) (pr-str sys-p))))
            (let [sym-ws (io/file dir "sym-workspace")]
              (when (try-create-symlink! sym-ws ws-dir)
                (let [ex (try (norm {:command ["/usr/bin/true"] :workspace-root sym-ws})
                              nil
                              (catch clojure.lang.ExceptionInfo e e))]
                  (is (some? ex) "Symlink :workspace-root must be rejected")
                  (is (= :invalid-workspace (:reason (ex-data ex)))))))
            (when-not (windows-os?)
              (let [{:keys [profile params]}
                    (macos-build {:command ["/usr/bin/true"]
                                  :workspace-root ws-canon
                                  :sandbox {:write-paths [ws-canon]
                                            :read-paths [ws-canon]}})]
                (is (= ws-canon (get params "WRITE_DIR_0")))
                (is (str/includes? profile "(allow file-read* file-write*\n  (subpath (param \"WRITE_DIR_0\")))"))))))

        (testing "core/normalize-policy enforces :workspace-access opt-down stripping and rejects overlapping :work-dir"
          (let [norm-fn (:normalize-policy @core-mod)
                n-rw (norm-fn {:command ["/usr/bin/true"]
                               :workspace-root ws-canon
                               :env {"CORDIS_WORKSPACE" ws-canon}
                               :sandbox {:network :none
                                         :write-paths [ws-canon]
                                         :read-paths [ws-canon]}})
                n-ro (norm-fn {:command ["/usr/bin/true"]
                               :workspace-root ws-canon
                               :env {"CORDIS_WORKSPACE" ws-canon}
                               :sandbox {:network :none
                                         :workspace-access :read-only
                                         :read-paths [ws-canon]}})
                n-none (norm-fn {:command ["/usr/bin/true"]
                                 :env {"CORDIS_WORKSPACE" ws-canon
                                       "cordis_workspace" ws-canon
                                       "KEEP_ME" "1"}
                                 :workspace-root ws-canon
                                 :sandbox {:network :none :workspace-access :none}})]
            (is (= :read-write (get-in n-rw [:sandbox :workspace-access])))
            (is (contains? (get-in n-rw [:sandbox :write-paths]) ws-canon))
            (is (contains? (get-in n-rw [:sandbox :read-paths]) ws-canon))
            (is (= ws-canon (:workspace-root n-rw)))
            (is (= ws-canon (get-in n-rw [:env "CORDIS_WORKSPACE"])))

            (is (= :read-only (get-in n-ro [:sandbox :workspace-access])))
            (is (not (contains? (get-in n-ro [:sandbox :write-paths]) ws-canon)))
            (is (contains? (get-in n-ro [:sandbox :read-paths]) ws-canon))
            (is (= ws-canon (:workspace-root n-ro)))
            (is (= ws-canon (get-in n-ro [:env "CORDIS_WORKSPACE"])))

            (is (= :none (get-in n-none [:sandbox :workspace-access])))
            (is (not (contains? (get-in n-none [:sandbox :write-paths]) ws-canon)))
            (is (not (contains? (get-in n-none [:sandbox :read-paths]) ws-canon)))
            (is (nil? (:workspace-root n-none)))
            (is (not (contains? (:env n-none) "CORDIS_WORKSPACE")))
            (is (not (contains? (:env n-none) "cordis_workspace")))
            (is (= "1" (get-in n-none [:env "KEEP_ME"])))

            ;; Round 1 opt-down enforcement: strip conflicting write/read/exec/literal grants and reject overlapping :work-dir
            (let [ws-sub (io/file ws-dir "nested")
                  ws-sibling (io/file dir "workspace-sibling")
                  dir-canon (.getCanonicalPath dir)
                  ws-sub-canon (.getCanonicalPath ws-sub)
                  ws-sib-canon (.getCanonicalPath ws-sibling)
                  _ (.mkdirs ws-sub)
                  _ (.mkdirs ws-sibling)
                  n-ro-strip (norm-fn {:command ["/usr/bin/true"]
                                       :workspace-root ws-canon
                                       :sandbox {:network :none
                                                 :workspace-access :read-only
                                                 :write-paths [ws-canon ws-sub-canon dir-canon outside-canon ws-sib-canon]
                                                 :read-paths [ws-canon outside-canon]}})
                  n-none-strip (norm-fn {:command ["/usr/bin/true"]
                                         :workspace-root ws-canon
                                         :sandbox {:network :none
                                                   :workspace-access :none
                                                   :write-paths [ws-canon ws-sub-canon dir-canon outside-canon ws-sib-canon]
                                                   :read-paths [ws-canon ws-sub-canon dir-canon outside-canon ws-sib-canon]
                                                   :exec-paths [ws-canon ws-sub-canon dir-canon outside-canon]
                                                   :read-literals [ws-canon ws-sub-canon dir-canon outside-canon]}})]
              (testing ":workspace-access :read-only strips workspace, child, and ancestor from :write-paths while preserving unrelated & sibling paths"
                (is (= #{outside-canon ws-sib-canon} (get-in n-ro-strip [:sandbox :write-paths])))
                (is (contains? (get-in n-ro-strip [:sandbox :read-paths]) ws-canon))
                (is (contains? (get-in n-ro-strip [:sandbox :read-paths]) outside-canon)))
              (testing ":workspace-access :none strips workspace, child, and ancestor from :read-paths, :write-paths, :exec-paths, and :read-literals"
                (is (= #{outside-canon ws-sib-canon} (get-in n-none-strip [:sandbox :write-paths])))
                (is (= #{outside-canon ws-sib-canon} (get-in n-none-strip [:sandbox :read-paths])))
                (is (= #{outside-canon} (get-in n-none-strip [:sandbox :exec-paths])))
                (is (= #{outside-canon} (get-in n-none-strip [:sandbox :read-literals])))
                (is (nil? (:workspace-root n-none-strip))))
              (when (or (macos?) (windows-os?))
                (testing "case-insensitive overlap strips differently-cased workspace path on macOS/Windows"
                  (let [ws-upper (.toUpperCase ws-canon Locale/ROOT)
                        n-ro-ci (norm-fn {:command ["/usr/bin/true"]
                                          :workspace-root ws-canon
                                          :sandbox {:network :none
                                                    :workspace-access :read-only
                                                    :write-paths [ws-upper outside-canon]}})]
                    (is (= #{outside-canon} (get-in n-ro-ci [:sandbox :write-paths]))))))
              (testing ":workspace-access :read-only and :none reject :work-dir overlapping workspace with :policy-violation"
                (doseq [acc [:read-only :none]
                        bad-wd [ws-canon ws-sub-canon dir-canon]]
                  (let [ex1 (try (norm-fn {:command ["/usr/bin/true"]
                                           :workspace-root ws-canon
                                           :work-dir bad-wd
                                           :sandbox {:network :none :workspace-access acc}})
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e))
                        ex2 (try (norm-fn {:command ["/usr/bin/true"]
                                           :workspace-root ws-canon
                                           :sandbox {:network :none :workspace-access acc :work-dir bad-wd}})
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e))]
                    (is (some? ex1) (str "Expected :policy-violation for top-level :work-dir " bad-wd " under " acc))
                    (is (= :policy-violation (:reason (ex-data ex1))))
                    (is (some? ex2) (str "Expected :policy-violation for :sandbox :work-dir " bad-wd " under " acc))
                    (is (= :policy-violation (:reason (ex-data ex2))))))))))

        (testing "tools.clj preserves :workspace-access in build-spawn-spec and works with sandbox.clj default injection"
          (let [dummy-exe (io/file dir (if (windows-os?) "ws-tool.exe" "ws-tool"))
                _ (spit dummy-exe "#!/bin/sh\nexit 0\n")
                _ (.setExecutable dummy-exe true)
                captured (atom [])
                {:keys [register-entrypoint register-plugin! entrypoint-value]}
                (cordis/application {:plugin-path h/plugin-path})]
            (register-entrypoint :sandbox/policy :enforce {:accepts? #{:enforce :disabled}})
            (register-entrypoint :sandbox/spawn
                                 (fn [spec]
                                   (swap! captured conj spec)
                                   {:pid 1
                                    :stdin nil
                                    :stdout (ByteArrayInputStream. (.getBytes "ok\n" StandardCharsets/UTF_8))
                                    :stderr (ByteArrayInputStream. (byte-array 0))
                                    :work-dir dir
                                    :alive? (constantly false)
                                    :exit-code (constantly 0)
                                    :wait-for (constantly true)
                                    :destroy! (constantly nil)
                                    :close! (constantly nil)})
                                 {:accepts? ifn?})
            (register-plugin! "cordis/plugins/llm/tools")
            (let [run-fn (entrypoint-value :tools/run)]
              (run-fn dummy-exe nil {} [] (constantly false) {})
              (run-fn dummy-exe nil {} [] (constantly false) {:workspace-access :read-only})
              (run-fn dummy-exe nil {} [] (constantly false) {:workspace-access :none})
              (is (not (contains? (:sandbox (nth @captured 0)) :workspace-access)))
              (is (= :read-only (get-in (nth @captured 1) [:sandbox :workspace-access])))
              (is (= :none (get-in (nth @captured 2) [:sandbox :workspace-access]))))))

        (testing "tools.clj catalog rejects settings-selected :tools/executable-dir overlapping :workspace/root"
          (let [ws-tools (io/file ws-dir "tools")
                outside-tools (io/file outside-dir "tools")
                _ (.mkdirs ws-tools)
                _ (.mkdirs outside-tools)
                check-catalog (fn [exec-dir]
                                (let [{:keys [register-entrypoint register-plugin! entrypoint-value] :as app}
                                      (cordis/application {:plugin-path h/plugin-path
                                                           :host-config {:workspace/root ws-canon}})]
                                  (register-entrypoint :settings/get (constantly {:tools/executable-dir (str exec-dir)}))
                                  (register-entrypoint :llm/optional-entrypoint
                                                       (fn [ctx k]
                                                         (try ((:entrypoint-value ctx) k)
                                                              (catch Exception _ nil))))
                                  (register-entrypoint :llm/check-argument-specs! (constantly nil))
                                  (register-plugin! "cordis/plugins/llm/tools")
                                  ((entrypoint-value :chat/tools) app)))]
            ;; Sibling outside tools directory is allowed
            (is (= {} (check-catalog outside-tools)))
            ;; Inside workspace, equal to workspace, and ancestor of workspace must be rejected
            (doseq [bad-dir [ws-tools ws-dir dir]]
              (let [ex (try (check-catalog bad-dir) nil (catch clojure.lang.ExceptionInfo e e))]
                (is (some? ex) (str "Expected :invalid-workspace for :tools/executable-dir " bad-dir))
                (is (= :invalid-workspace (:reason (ex-data ex))) (str bad-dir))))
            ;; Symlink inside workspace pointing outside must also be rejected
            (let [sym-tools (io/file ws-dir "sym-tools")]
              (when (try-create-symlink! sym-tools outside-tools)
                (let [ex (try (check-catalog sym-tools) nil (catch clojure.lang.ExceptionInfo e e))]
                  (is (some? ex) "Symlink inside workspace for :tools/executable-dir must be rejected")
                  (is (= :invalid-workspace (:reason (ex-data ex)))))))))

        (when (macos?)
          (testing "live Seatbelt enforces :read-write (default), :read-only, and :none workspace access"
            (let [py (python-cmd)
                  {:keys [register-plugin! entrypoint-value]}
                  (cordis/application {:plugin-path h/plugin-path
                                       :host-config {:workspace/root ws-canon}})
                  _ (register-plugin! "cordis/plugins/llm/sandbox")
                  spawn! (entrypoint-value :sandbox/spawn)
                  run-ws! (fn [spec]
                            (let [proc (spawn! spec)]
                              (try
                                (let [out-fut (future (slurp (:stdout proc) :encoding "UTF-8"))
                                      err-fut (future (slurp (:stderr proc) :encoding "UTF-8"))
                                      exited? ((:wait-for proc) 15000)]
                                  (when-not exited?
                                    ((:destroy! proc))
                                    ((:wait-for proc) 2000))
                                  {:exited? exited?
                                   :exit-code ((:exit-code proc))
                                   :stdout (deref out-fut 5000 "")
                                   :stderr (deref err-fut 5000 "")})
                                (finally
                                  ((:close! proc))))))
                  probe-code (str "import json, os, sys\n"
                                  "ws_arg, out_file, out_new = sys.argv[1], sys.argv[2], sys.argv[3]\n"
                                  "def try_op(fn):\n"
                                  "    try:\n"
                                  "        return fn()\n"
                                  "    except PermissionError as e:\n"
                                  "        return f'denied:{e.errno}'\n"
                                  "    except OSError as e:\n"
                                  "        return f'oserror:{e.errno}'\n"
                                  "ws_env = os.environ.get('CORDIS_WORKSPACE')\n"
                                  "created = os.path.join(ws_arg, 'created.txt')\n"
                                  "temp_del = os.path.join(ws_arg, 'to-delete.txt')\n"
                                  "res = {\n"
                                  "    'env_ws': ws_env,\n"
                                  "    'read_ws': try_op(lambda: 'ok:' + open(os.path.join(ws_arg, 'existing.txt'), 'r', encoding='utf-8').read()),\n"
                                  "    'create_ws': try_op(lambda: (open(created, 'w', encoding='utf-8').write('v1'), 'ok')[1]),\n"
                                  "    'edit_ws': try_op(lambda: (open(created, 'w', encoding='utf-8').write('v2'), open(created, 'r', encoding='utf-8').read())[1]),\n"
                                  "    'create_del': try_op(lambda: (open(temp_del, 'w', encoding='utf-8').write('x'), os.unlink(temp_del), 'ok')[2]),\n"
                                  "    'read_outside': try_op(lambda: 'ok:' + open(out_file, 'r', encoding='utf-8').read()),\n"
                                  "    'write_outside': try_op(lambda: (open(out_new, 'w', encoding='utf-8').write('escaped'), 'ok')[1]),\n"
                                  "}\n"
                                  "print(json.dumps(res))\n")
                  outside-new (.getCanonicalPath (io/file outside-dir "escaped.txt"))
                  ;; (a) Default (:read-write) with NO explicit :write-paths or :read-paths
                  res-rw (run-ws! {:command (into py ["-c" probe-code ws-canon (.getCanonicalPath outside-file) outside-new])
                                   :sandbox {:network :none :allow-subprocesses? false}})
                  out-rw (json/read-str (:stdout res-rw) :key-fn keyword)]
              (is (= 0 (:exit-code res-rw)) (:stderr res-rw))
              (is (= ws-canon (:env_ws out-rw)))
              (is (= "ok:workspace-seed" (:read_ws out-rw)))
              (is (= "ok" (:create_ws out-rw)))
              (is (= "v2" (:edit_ws out-rw)))
              (is (= "ok" (:create_del out-rw)))
              (is (= "v2" (slurp (io/file ws-dir "created.txt"))))
              (is (not (.exists (io/file ws-dir "to-delete.txt"))))
              (is (= "denied:1" (:read_outside out-rw)))
              (is (= "denied:1" (:write_outside out-rw)))
              (is (not (.exists (io/file outside-new))))

              ;; (b) :workspace-access :read-only allows reading and blocks writing (even if caller passes :write-paths [ws-canon])
              (let [res-ro (run-ws! {:command (into py ["-c" probe-code ws-canon (.getCanonicalPath outside-file) outside-new])
                                     :sandbox {:network :none
                                               :allow-subprocesses? false
                                               :workspace-access :read-only
                                               :write-paths [ws-canon]}})
                    out-ro (json/read-str (:stdout res-ro) :key-fn keyword)]
                (is (= 0 (:exit-code res-ro)) (:stderr res-ro))
                (is (= ws-canon (:env_ws out-ro)))
                (is (= "ok:workspace-seed" (:read_ws out-ro)))
                (is (= "denied:1" (:create_ws out-ro)))
                (is (= "denied:1" (:edit_ws out-ro)))
                (is (= "denied:1" (:create_del out-ro)))
                (is (= "denied:1" (:write_outside out-ro))))

              ;; (c) :workspace-access :none blocks both reading and writing (even if caller passes explicit ws grants) and strips CORDIS_WORKSPACE
              (let [res-none (run-ws! {:command (into py ["-c" probe-code ws-canon (.getCanonicalPath outside-file) outside-new])
                                       :env {"CORDIS_WORKSPACE" ws-canon}
                                       :sandbox {:network :none
                                                 :allow-subprocesses? false
                                                 :workspace-access :none
                                                 :read-paths [ws-canon]
                                                 :write-paths [ws-canon]
                                                 :read-literals [ws-canon]}})
                    out-none (json/read-str (:stdout res-none) :key-fn keyword)]
                (is (= 0 (:exit-code res-none)) (:stderr res-none))
                (is (nil? (:env_ws out-none)))
                (is (= "denied:1" (:read_ws out-none)))
                (is (= "denied:1" (:create_ws out-none)))
                (is (= "denied:1" (:edit_ws out-none)))
                (is (= "denied:1" (:create_del out-none)))
                (is (= "denied:1" (:read_outside out-none)))
                (is (= "denied:1" (:write_outside out-none)))))))))))

(deftest core-utilities-in-process-and-containment-test
  (testing "llm/core-utilities.clj loads with zero reflection warnings, runs all 5 tools standalone, enforces workspace containment, and reloads cleanly"
    (let [sw (StringWriter.)]
      (require 'cordis.fs 'cordis.workspace)
      (let [{:keys [register-plugin! close!]} (cordis/application {:plugin-path h/plugin-path})]
        (try
          (register-plugin! "cordis/plugins/llm/libraries")
          (register-plugin! "cordis/plugins/llm/common")
          (binding [*warn-on-reflection* true
                    *err* sw]
            (register-plugin! "cordis/plugins/llm/core-utilities"))
          (finally (close!))))
      (is (= "" (str sw)) (str "Unexpected reflection warnings in core-utilities.clj:\n" sw)))

    (h/with-temp-dir
      (fn [dir]
        (let [ws (io/file dir "workspace")
              outside (io/file dir "outside-secret.txt")
              outside-dir (io/file dir "outside-dir")
              note (io/file ws "notes.txt")
              sym-file (io/file ws "escape-link.txt")
              sym-dir (io/file ws "escape-dir")
              _ (.mkdirs ws)
              _ (.mkdirs outside-dir)
              _ (spit outside "TOP-SECRET" :encoding "UTF-8")
              _ (spit (io/file outside-dir "inner.txt") "NESTED-SECRET" :encoding "UTF-8")
              _ (spit note "\uFEFFalpha β one two\n" :encoding "UTF-8")
              {:keys [register-plugin! reload-plugin! entrypoint-value close!] :as app}
              (cordis/application {:plugin-path h/plugin-path
                                   :host-config {:workspace/root (.getCanonicalPath ws)}})]
          (try
            (doseq [id ["llm/libraries" "llm/common" "llm/sandbox" "llm/core-utilities"]]
              (register-plugin! (str "cordis/plugins/" id)))
            (let [tools-fn (fn [] ((get-in (entrypoint-value :chat/extensions) [:core-utilities :tools]) app))
                  tools (tools-fn)
                  call (fn [tname args] ((get-in tools [tname :invoke!]) args (constantly false)))]
              (is (= #{"date_difference" "hash_file" "read_text_file" "search_text" "edit"}
                     (set (keys tools))))
              (doseq [ro ["date_difference" "hash_file" "read_text_file" "search_text"]]
                (is (true? (get-in tools [ro :read-only?])) ro)
                (is (true? (get-in tools [ro :typed-args?])) ro))
              (is (false? (get-in tools ["edit" :read-only?])))
              (is (true? (get-in tools ["edit" :typed-args?])))

              ;; 1. date_difference
              (let [res (call "date_difference" {:start_date "2024-02-28" :end_date "2024-03-01"})]
                (is (= "succeeded" (:status res)))
                (is (= {:start_date "2024-02-28" :start_weekday "Wednesday"
                        :end_date "2024-03-01" :end_weekday "Friday"
                        :elapsed_calendar_days 2 :inclusive_calendar_days 3}
                       (json/read-str (:stdout res) :key-fn keyword))))

              ;; 2. hash_file
              (let [res (call "hash_file" {:uuid "notes.txt"})
                    data (json/read-str (:stdout res) :key-fn keyword)]
                (is (= "succeeded" (:status res)))
                (is (= "notes.txt" (:uuid data)))
                (is (= (.length note) (:bytes data)))
                (is (= 64 (count (:sha256 data)))))

              ;; 3. read_text_file (BOM stripped at offset 0, byte pagination)
              (let [res (call "read_text_file" {:uuid "notes.txt" :offset 0 :limit 28000})]
                (is (= "succeeded" (:status res)))
                (is (= "alpha β one two\n" (:stdout res))))

              ;; 4. search_text
              (let [res (call "search_text" {:uuid "notes.txt" :query "β" :offset 0})
                    data (json/read-str (:stdout res) :key-fn keyword)]
                (is (= "succeeded" (:status res)))
                (is (= 1 (count (:matches data))))
                (is (= 9 (get-in data [:matches 0 :match_offset]))))

              ;; 5. edit (concurrent serialization + no .edit.lock leftover)
              (let [f1 (future (call "edit" {:uuid "notes.txt" :old_text "one" :new_text "ONE" :replace_all false}))
                    f2 (future (call "edit" {:uuid "notes.txt" :old_text "two" :new_text "TWO" :replace_all false}))]
                (is (= ["succeeded" "succeeded"] (mapv :status [@f1 @f2])))
                (is (= "\uFEFFalpha β ONE TWO\n" (slurp note :encoding "UTF-8")))
                (is (not (.exists (io/file ws ".edit.lock")))))

              ;; 6. Workspace escape & symlink containment
              (doseq [bad-ref ["../outside-secret.txt" (.getAbsolutePath outside)]]
                (doseq [[tname args] [["hash_file" {:uuid bad-ref}]
                                      ["read_text_file" {:uuid bad-ref :offset 0 :limit 100}]
                                      ["search_text" {:uuid bad-ref :query "SECRET" :offset 0}]
                                      ["edit" {:uuid bad-ref :old_text "TOP" :new_text "HACK" :replace_all false}]]]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected the UUID"
                        (call tname args))
                      (str tname " must reject " bad-ref))))

              (when (try-create-symlink! sym-file outside)
                (doseq [[tname args] [["hash_file" {:uuid "escape-link.txt"}]
                                      ["read_text_file" {:uuid "escape-link.txt" :offset 0 :limit 100}]
                                      ["search_text" {:uuid "escape-link.txt" :query "SECRET" :offset 0}]
                                      ["edit" {:uuid "escape-link.txt" :old_text "TOP" :new_text "HACK" :replace_all false}]]]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unavailable"
                        (call tname args))
                      (str tname " must reject symlink escaping workspace")))
                (is (= "TOP-SECRET" (slurp outside :encoding "UTF-8"))))

              (when (try-create-dir-link! sym-dir outside-dir)
                (doseq [[tname args] [["hash_file" {:uuid "escape-dir/inner.txt"}]
                                      ["read_text_file" {:uuid "escape-dir/inner.txt" :offset 0 :limit 100}]
                                      ["search_text" {:uuid "escape-dir/inner.txt" :query "SECRET" :offset 0}]
                                      ["edit" {:uuid "escape-dir/inner.txt" :old_text "NESTED" :new_text "HACK" :replace_all false}]]]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unavailable"
                        (call tname args))
                      (str tname " must reject parent-dir symlink escaping workspace")))
                (is (= "NESTED-SECRET" (slurp (io/file outside-dir "inner.txt") :encoding "UTF-8"))))

              ;; 7. Live plugin reload preserves functionality cleanly
              (reload-plugin! "cordis/plugins/llm/core-utilities")
              (let [reloaded-edit (get-in (tools-fn) ["edit" :invoke!])
                    res (reloaded-edit {:uuid "notes.txt" :old_text "ONE" :new_text "1" :replace_all false}
                                       (constantly false))]
                (is (= "succeeded" (:status res)))
                (is (= "\uFEFFalpha β 1 TWO\n" (slurp note :encoding "UTF-8")))))
            (finally
              (close!))))))))

(deftest audit-phase2-sandbox-security-regressions
  (testing "P0 #1: core/spawn-process! tracks destroy! before wait-for/close! so on-close sees was-alive?=true"
    (let [core (load-anonymous-module core-file)
          spawn-process! (:spawn-process! core)
          seen-killed (atom nil)
          seen-clean (atom nil)]
      (when-not (windows-os?)
        ;; 1. Caller calls destroy! + wait-for BEFORE close! (exact tools.clj timeout/cancel sequence)
        (let [proc (spawn-process! {:command ["/bin/sleep" "30"]
                                    :stdin :null
                                    :stderr :pipe
                                    :on-close #(reset! seen-killed %)})]
          ((:destroy! proc))
          (is (true? ((:wait-for proc) 3000)))
          (is (false? ((:alive? proc))))
          ((:close! proc))
          (is (true? @seen-killed)
              "on-close MUST receive true when destroy! was called prior to wait-for and close!"))
        ;; 2. Normal clean exit without destroy! passes was-alive?=false
        (let [proc (spawn-process! {:command ["/usr/bin/true"]
                                    :stdin :null
                                    :stderr :pipe
                                    :on-close #(reset! seen-clean %)})]
          (is (true? ((:wait-for proc) 3000)))
          ((:close! proc))
          (is (false? @seen-clean)
              "on-close MUST receive false after normal clean exit")))))

  (testing "P0 #1 & P2 #15: win32 prepare-spawn unconditional --revoke-grants, fail-closed profile retirement, workspace-access bucket isolation, and run-helper-sync! pipe/env safety"
    (let [win32 (load-anonymous-module win32-file)
          prepare-spawn (:prepare-spawn win32)
          checkout-profile! (:checkout-profile! win32)
          release-profile! (:release-profile! win32)
          retire-profile! (:retire-profile! win32)
          run-helper-sync! (:run-helper-sync! win32)]
      ;; 1. Profile bucket isolation across :workspace-access modes
      (let [st (atom {:free {} :all #{} :swept? true})
            c-rw (checkout-profile! st "alice" :none :read-write)
            p-rw (:profile c-rw)
            _ (release-profile! st :none :read-write c-rw)
            p-none (:profile (checkout-profile! st "alice" :none :none))
            p-ro (:profile (checkout-profile! st "alice" :none :read-only))]
        (is (not= p-rw p-none)
            ":read-write profile SID must NEVER be recycled to :workspace-access :none")
        (is (not= p-rw p-ro)
            ":read-write profile SID must NEVER be recycled to :workspace-access :read-only")
        (is (not= p-none p-ro))
        (let [c-rw2 (checkout-profile! st "alice" :none :read-write)]
          (is (= p-rw (:profile c-rw2))
              "Same [network workspace-access] bucket may recycle cleanly revoked profile")
          (retire-profile! st c-rw2))
        (is (not (contains? (:all @st) p-rw)))
        (is (not= p-rw (:profile (checkout-profile! st "alice" :none :read-write)))))

      (when-not (windows-os?)
        (h/with-temp-dir
          (fn [dir]
            (let [log-file (io/file dir "helper.log")
                  env-file (io/file dir "helper-env.txt")
                  work-dir (io/file dir "wd")
                  _ (.mkdirs work-dir)
                  make-mock-helper
                  (fn [fname body]
                    (let [f (io/file dir fname)]
                      (spit f (str "#!/bin/sh\n" body "\n"))
                      (.setExecutable f true)
                      f))
                  base-spec (fn [ws-access]
                              {:command ["C:\\Windows\\System32\\cmd.exe" "/c" "echo" "hi"]
                               :cwd (.getPath work-dir)
                               :work-dir work-dir
                               :env {"FOO" "bar"}
                               :sandbox {:network :none
                                         :workspace-access ws-access
                                         :read-paths []
                                         :read-literals []
                                         :write-paths [(.getPath work-dir)]
                                         :exec-paths []
                                         :allow-subprocesses? false}})]

              ;; 2. P2 #15: run-helper-sync! discards massive stdout+stderr without deadlock and strips host secrets
              (let [noisy-helper
                    (make-mock-helper
                      "noisy-helper.sh"
                      (str "env > " (pr-str (.getPath env-file)) "\n"
                           "dd if=/dev/zero bs=1024 count=128 2>/dev/null | tr '\\0' 'A'\n"
                           "dd if=/dev/zero bs=1024 count=128 2>/dev/null | tr '\\0' 'B' >&2\n"
                           "exit 0"))
                    rc (run-helper-sync! noisy-helper ["--noop"] 5000)
                    helper-env-text (slurp env-file :encoding "UTF-8")
                    helper-keys (into #{}
                                      (keep #(some-> (str/split % #"=" 2) first not-empty))
                                      (str/split-lines helper-env-text))]
                (is (= 0 rc) "run-helper-sync! must not deadlock when helper emits >128 KiB to stdout & stderr")
                (is (not (contains? helper-keys "OPENROUTER_API_KEY")))
                (is (not (contains? helper-keys "HOME")))
                (is (not (contains? helper-keys "USER"))))

              ;; 3. P0 #1 Scenario A: Helper killed via TerminateProcess before close! -> was-alive?=false, cfg STILL EXISTS
              ;;    on-close MUST unconditionally run --revoke-grants; when it succeeds and deletes cfg, profile recycles.
              (spit log-file "")
              (let [st (atom {:free {} :all #{} :swept? true})
                    ok-revoke-helper
                    (make-mock-helper
                      "ok-revoke.sh"
                      (str "echo \"$*\" >> " (pr-str (.getPath log-file)) "\n"
                           "if [ \"$1\" = \"--revoke-grants\" ]; then\n"
                           "  rm -f \"$2\"\n"
                           "  exit 0\n"
                           "fi\n"
                           "exit 0"))
                    prepared (prepare-spawn (base-spec :read-write) {:exe ok-revoke-helper :state st :skip-sweep? true})
                    [_ flag cfg-path del-flag] (:command prepared)]
                (is (= "--run" flag))
                (is (= "--delete-config" del-flag))
                (is (.exists (io/file cfg-path)) "cfg file exists before helper runs")
                ;; Simulate TerminateProcess before close!: cfg-path still exists, was-alive? = false
                ((:on-close prepared) false)
                (let [logged (slurp log-file :encoding "UTF-8")]
                  (is (str/includes? logged (str "--revoke-grants " cfg-path " --delete-config"))
                      "on-close MUST run --revoke-grants unconditionally when cfg-path still exists even if was-alive?=false")
                  (is (not (str/includes? logged "--delete-profile")))
                  (is (not (.exists (io/file cfg-path))))
                  (is (= 1 (count (get-in @st [:free [:none :read-write]])))
                      "Profile recycles only after --revoke-grants succeeds and deletes cfg-path")))

              ;; 4. P0 #1 Scenario B: --revoke-grants FAILS (non-zero exit) -> MUST retire & --delete-profile, NEVER recycle!
              (spit log-file "")
              (let [st (atom {:free {} :all #{} :swept? true})
                    fail-revoke-helper
                    (make-mock-helper
                      "fail-revoke.sh"
                      (str "echo \"$*\" >> " (pr-str (.getPath log-file)) "\n"
                           "if [ \"$1\" = \"--revoke-grants\" ]; then exit 126; fi\n"
                           "exit 0"))
                    prepared (prepare-spawn (base-spec :read-write) {:exe fail-revoke-helper :state st :skip-sweep? true})
                    [_ _ cfg-path _] (:command prepared)
                    profile (first (:all @st))]
                ((:on-close prepared) false)
                (let [logged (slurp log-file :encoding "UTF-8")]
                  (is (str/includes? logged (str "--revoke-grants " cfg-path " --delete-config")))
                  (is (str/includes? logged (str "--delete-profile " profile))
                      "Failed --revoke-grants MUST delete the AppContainer profile instead of recycling its SID")
                  (is (empty? (:all @st)) "Retired profile must be removed from :all")
                  (is (empty? (get-in @st [:free [:none :read-write]]))
                      "Retired profile must NEVER be returned to :free")
                  (is (not (.exists (io/file cfg-path))) "Temp cfg file must still be cleaned up")))

              ;; 5. P0 #1 Scenario C: Clean exit where cmd_run revoked & deleted cfg-path -> no redundant revoke, clean recycle
              (spit log-file "")
              (let [st (atom {:free {} :all #{} :swept? true})
                    noop-helper (make-mock-helper "noop.sh" (str "echo \"$*\" >> " (pr-str (.getPath log-file)) "\nexit 0"))
                    prepared (prepare-spawn (base-spec :read-write) {:exe noop-helper :state st :skip-sweep? true})
                    [_ _ cfg-path _] (:command prepared)]
                ;; Simulate cmd_run completing revoke_path_list and deleting cfg_path
                (.delete (io/file cfg-path))
                ((:on-close prepared) false)
                (is (str/blank? (slurp log-file :encoding "UTF-8"))
                    "Clean exit with deleted cfg-path needs no fallback helper invocation")
                (is (= 1 (count (get-in @st [:free [:none :read-write]])))))))))))

  (when-not (windows-os?)
    (testing "P1 #6: macOS :allow-libreoffice-ipc? scopes to exact per-work-dir OSL_PIPE literal and denies /private/tmp listing & host OSL_PIPE sockets"
      (let [core (load-anonymous-module core-file)
            macos (:macos @core-mod)
            build-profile (:build-profile macos)
            lo-pipe-paths (:libreoffice-pipe-paths macos)]
        (h/with-temp-dir
          (fn [dir]
            (let [wd1 (io/file dir "wd1")
                  wd2 (io/file dir "wd2")
                  _ (.mkdirs wd1)
                  _ (.mkdirs wd2)
                  spec1 ((:normalize-policy core)
                         {:command ["/bin/sh" "-c" "true"]
                          :work-dir wd1
                          :sandbox {:network :none :allow-libreoffice-ipc? true :allow-subprocesses? true}}
                         :enforce)
                  spec2 ((:normalize-policy core)
                         {:command ["/bin/sh" "-c" "true"]
                          :work-dir wd2
                          :sandbox {:network :none :allow-libreoffice-ipc? true :allow-subprocesses? true}}
                         :enforce)
                  res1 (build-profile spec1)
                  res2 (build-profile spec2)
                  prof1 (:profile res1)
                  pipes1 (lo-pipe-paths (.getCanonicalPath wd1))
                  pipes2 (lo-pipe-paths (.getCanonicalPath wd2))]
              (is (not (str/includes? prof1 "regex #\"^/private/tmp/OSL_PIPE_\""))
                  "Must NEVER emit wildcard /private/tmp/OSL_PIPE_ regex")
              (is (not (str/includes? prof1 "file-read-data file-write-data (literal \"/private/tmp\")"))
                  "Must NEVER grant file-read-data (directory listing) on /private/tmp")
              (is (str/includes? prof1 "(allow file-write-data (literal \"/private/tmp\"))"))
              (is (str/includes? prof1 "(literal (param \"LO_PIPE_0\"))"))
              (is (= (first pipes1) (get-in res1 [:params "LO_PIPE_0"])))
              (is (not= (first pipes1) (first pipes2))
                  "Distinct work-dirs must get distinct OSL_PIPE paths")

              ;; Live Seatbelt check: ls /private/tmp is DENIED, unrelated host OSL_PIPE socket is DENIED, own LO_PIPE is ALLOWED
              (let [py (python-cmd)
                    victim-sock (io/file "/private/tmp" (str "OSL_PIPE_999999_SingleOfficeIPC_victim_" (UUID/randomUUID)))
                    own-pipe (io/file (first pipes1))
                    ls-res (let [p ((:spawn! core)
                                    {:command ["/bin/ls" "/private/tmp"]
                                     :work-dir wd1
                                     :sandbox {:network :none :allow-libreoffice-ipc? true :allow-subprocesses? false}}
                                    :enforce)]
                             (try
                               ((:wait-for p) 5000)
                               {:exit ((:exit-code p)) :err (slurp (:stderr p))}
                               (finally ((:close! p)))))
                    victim-res (let [p ((:spawn! core)
                                        {:command (into py ["-c"
                                                            (str "import socket, sys\n"
                                                                 "s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)\n"
                                                                 "try:\n"
                                                                 "  s.bind(" (pr-str (.getPath victim-sock)) ")\n"
                                                                 "  print('ESCAPED')\n"
                                                                 "  sys.exit(0)\n"
                                                                 "except OSError as e:\n"
                                                                 "  print('BLOCKED', e.errno)\n"
                                                                 "  sys.exit(42)\n")])
                                         :work-dir wd1
                                         :sandbox {:network :none :allow-libreoffice-ipc? true :allow-subprocesses? false}}
                                        :enforce)]
                                 (try
                                   ((:wait-for p) 5000)
                                   {:exit ((:exit-code p)) :out (slurp (:stdout p)) :err (slurp (:stderr p))}
                                   (finally
                                     ((:close! p))
                                     (.delete victim-sock))))
                    own-res (let [p ((:spawn! core)
                                     {:command (into py ["-c"
                                                         (str "import os, socket, sys\n"
                                                              "path = " (pr-str (.getPath own-pipe)) "\n"
                                                              "s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)\n"
                                                              "try:\n"
                                                              "  s.bind(path)\n"
                                                              "  s.close()\n"
                                                              "  os.unlink(path)\n"
                                                              "  print('OK')\n"
                                                              "  sys.exit(0)\n"
                                                              "except OSError as e:\n"
                                                              "  print('FAILED', e)\n"
                                                              "  sys.exit(1)\n")])
                                      :work-dir wd1
                                      :sandbox {:network :none :allow-libreoffice-ipc? true :allow-subprocesses? false}}
                                     :enforce)]
                              (try
                                ((:wait-for p) 5000)
                                {:exit ((:exit-code p)) :out (slurp (:stdout p)) :err (slurp (:stderr p))}
                                (finally
                                  ((:close! p))
                                  (.delete own-pipe))))]
                (is (not= 0 (:exit ls-res))
                    (str "ls /private/tmp must be DENIED even with :allow-libreoffice-ipc? true, got: " ls-res))
                (is (= 42 (:exit victim-res))
                    (str "Binding unrelated /private/tmp/OSL_PIPE_* must be DENIED, got: " victim-res))
                (is (= 0 (:exit own-res))
                    (str "Binding own work-dir LO_PIPE literal must be ALLOWED, got: " own-res))))))))

    (testing "P2 #17: macOS infer-runtime-dirs and file-read-metadata respect :workspace-access :none"
      (let [core (load-anonymous-module core-file)
            macos (:macos @core-mod)
            build-profile (:build-profile macos)]
        (h/with-temp-dir
          (fn [dir]
            (let [ws (io/file dir "secret-workspace")
                  secret-file (io/file ws "confidential.txt")
                  ws-venv (io/file ws "venv")
                  ws-py (io/file ws-venv "bin" "python3")
                  wd (io/file dir "isolated-wd")
                  _ (.mkdirs wd)
                  _ (io/make-parents ws-py)
                  _ (spit (io/file ws-venv "pyvenv.cfg") "home = /usr/bin\n")
                  _ (spit ws-py "#!/bin/sh\necho hi\n")
                  _ (.setExecutable ws-py true)
                  _ (spit secret-file "TOP-SECRET")
                  ws-canon (.getCanonicalPath ws)
                  ;; 1. Conflicting executable inside denied workspace MUST fail closed under :workspace-access :none
                  norm ((:normalize-policy core)
                        {:command [(.getAbsolutePath ws-py)]
                         :work-dir wd
                         :workspace-root ws
                         :sandbox {:network :none :workspace-access :none}}
                        :enforce)]
              (is (= ws-canon (get-in norm [:sandbox :denied-workspace-root])))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"overlaps denied :workspace-root"
                                    (build-profile norm)))
              ;; 1b. :work-dir fallback with symlinked ancestor under denied workspace must preserve lexical :raw-cwd
              (let [outside-parent (io/file dir "outside-parent")
                    outside-work (io/file outside-parent "work")
                    outside-tool (io/file outside-work "bin" "tool")
                    _ (io/make-parents outside-tool)
                    _ (spit outside-tool "#!/bin/sh\necho hi\n")
                    _ (.setExecutable outside-tool true)
                    sym-parent (io/file ws "sym-parent")
                    _ (Files/createSymbolicLink (.toPath sym-parent) (.toPath outside-parent)
                                                (make-array FileAttribute 0))
                    lex-wd (io/file sym-parent "work")
                    norm-wd ((:normalize-policy core)
                             {:command ["./bin/tool"]
                              :work-dir lex-wd
                              :workspace-root ws
                              :sandbox {:network :none :workspace-access :none}}
                             :enforce)]
                (is (= (.toString (.normalize (.toAbsolutePath (.toPath lex-wd))))
                       (:raw-cwd norm-wd))
                    ":work-dir fallback must preserve lexical :raw-cwd")
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"overlaps denied :workspace-root"
                                      (build-profile norm-wd))))
              ;; 2. Live Seatbelt check: stat() and open() on workspace file under :workspace-access :none are DENIED
              (let [py (python-cmd)
                    norm2 ((:normalize-policy core)
                           {:command (into py ["-c"
                                               (str "import os, sys\n"
                                                    "p = " (pr-str (.getCanonicalPath secret-file)) "\n"
                                                    "try:\n"
                                                    "  os.stat(p)\n"
                                                    "  print('LEAKED_STAT')\n"
                                                    "  sys.exit(0)\n"
                                                    "except PermissionError:\n"
                                                    "  pass\n"
                                                    "try:\n"
                                                    "  open(p, 'r').read()\n"
                                                    "  print('LEAKED_DATA')\n"
                                                    "  sys.exit(0)\n"
                                                    "except PermissionError:\n"
                                                    "  print('DENIED')\n"
                                                    "  sys.exit(43)\n")])
                            :work-dir wd
                            :workspace-root ws
                            :sandbox {:network :none :workspace-access :none}}
                           :enforce)
                    {:keys [profile params]} (build-profile norm2)
                    prof2 profile
                    grant-vals (keep (fn [[k v]] (when-not (= k "DENIED_WS_ROOT") v)) params)
                    p ((:spawn! core)
                       {:command (:command norm2)
                        :work-dir wd
                        :workspace-root ws
                        :sandbox {:network :none :workspace-access :none}}
                       :enforce)]
                (is (not (some #(str/starts-with? % ws-canon) grant-vals))
                    (str "No Seatbelt grant param may overlap denied workspace, got: " grant-vals))
                (is (str/includes? prof2 "(deny file-read* file-write* file-map-executable process-exec (subpath (param \"DENIED_WS_ROOT\")))"))
                (is (str/includes? prof2 "(deny file-read-metadata (subpath (param \"DENIED_WS_ROOT\")))"))
                (try
                  ((:wait-for p) 5000)
                  (is (= 43 ((:exit-code p)))
                      (str "stat() on workspace file under :workspace-access :none must be DENIED, stdout="
                           (slurp (:stdout p)) " stderr=" (slurp (:stderr p))))
                  (finally
                    ((:close! p))))))))))))

(deftest platform-audit-sandbox-regressions
  (testing "Missed P0: Windows venv resolution refuses base runtime overlapping denied :workspace-root under :workspace-access :none"
    (h/with-temp-dir
      (fn [dir]
        (let [win32 (load-anonymous-module win32-file)
              core (load-anonymous-module core-file)
              build-cfg (:build-run-config win32)
              ws (io/file dir "ws")
              base-py-dir (io/file ws "base-python")
              base-py (io/file base-py-dir "python.exe")
              venv-dir (io/file dir "venv")
              venv-scripts (io/file venv-dir "Scripts")
              venv-py (io/file venv-scripts "python.exe")
              wd (io/file dir "wd")]
          (.mkdirs base-py-dir)
          (.mkdirs venv-scripts)
          (.mkdirs wd)
          (spit base-py "fake-base-python")
          (spit venv-py "fake-venv-python")
          (spit (io/file venv-dir "pyvenv.cfg")
                (str "home = " (.getCanonicalPath base-py-dir) "\n"))
          (let [norm ((:normalize-policy core)
                      {:command [(.getAbsolutePath venv-py)]
                       :work-dir wd
                       :workspace-root ws
                       :sandbox {:network :none :workspace-access :none}}
                      :enforce)
                ex (try
                     (build-cfg norm "Cordis.Sandbox.Off.0123456789ab.42.11111111")
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
            (is (some? ex) "Venv base runtime inside denied workspace MUST fail closed")
            (is (= :policy-violation (:reason (ex-data ex)))))))))

  (testing "P1-4: macOS Seatbelt emits DENIED_WS_ROOT deny AFTER allow file-read* rules and folds case in overlap checks"
    (when (macos?)
      (h/with-temp-dir
        (fn [dir]
          (let [macos (load-anonymous-module macos-file)
                core (load-anonymous-module core-file)
                ws (io/file dir "SecretWorkspace")
                wd (io/file dir "wd")
                _ (.mkdirs ws)
                _ (.mkdirs wd)
                norm ((:normalize-policy core)
                      {:command ["/usr/bin/true"]
                       :work-dir wd
                       :workspace-root ws
                       :sandbox {:network :none :workspace-access :none}}
                      :enforce)
                ;; Pass a case-differing path directly to build-profile to verify backend case-folding
                spec-with-case-alias (assoc-in norm [:sandbox :read-paths]
                                               [(str/lower-case (.getCanonicalPath ws))])
                {:keys [profile params]} ((:build-profile macos) spec-with-case-alias)
                deny-idx (.lastIndexOf ^String profile "(deny file-read-metadata (subpath (param \"DENIED_WS_ROOT\")))")
                allow-idx (.lastIndexOf ^String profile "(allow file-read*")]
            (is (not (some #(str/starts-with? (key %) "READ_DIR_") params))
                "Case-differing alias of denied workspace must be stripped from READ_DIR_*")
            (is (pos? deny-idx))
            (is (> deny-idx allow-idx)
                "DENIED_WS_ROOT deny rule must appear after allow file-read* rules"))))))

  (testing "P1-5 & Missed P1 #4: post-exit destroy! keeps was-alive?=false, release-profile! is idempotent, and closed pool rejects checkouts"
    (let [core (load-anonymous-module core-file)
          win32 (load-anonymous-module win32-file)
          checkout! (:checkout-profile! win32)
          release! (:release-profile! win32)]
      (when-not (windows-os?)
        (let [seen (atom nil)
              proc ((:spawn-process! core) {:command ["/usr/bin/true"]
                                            :stdin :null
                                            :stderr :pipe
                                            :on-close #(reset! seen %)})]
          (is (true? ((:wait-for proc) 3000)))
          (is (false? ((:alive? proc))))
          ;; Calling destroy! AFTER clean exit must NOT mark the process as killed/was-alive?
          ((:destroy! proc))
          ((:close! proc))
          (is (false? @seen) "Post-exit destroy! must pass was-alive?=false so healthy Win32 profile is not retired")))

      ;; Token-guarded release: stale checkout or bare name CANNOT release/retire a reused profile
      (let [st (atom {:free {} :in-use {} :all #{} :closed? false :swept? true})
            retire! (:retire-profile! win32)
            c1 (checkout! st "alice" :none :read-write)]
        (release! st :none :read-write c1)
        (let [c2 (checkout! st "alice" :none :read-write)]
          (is (= (:profile c1) (:profile c2)))
          ;; Stale c1 token and bare string name must both be ignored while c2 owns the profile
          (release! st :none :read-write c1)
          (release! st :none :read-write (:profile c2))
          (retire! st c1)
          (retire! st (:profile c2))
          (let [c3 (checkout! st "alice" :none :read-write)]
            (is (not= (:profile c2) (:profile c3))
                "Stale release or bare name MUST NOT free a profile currently owned by c2"))
          (is (contains? (:all @st) (:profile c2)))))

      ;; Closed pool rejects new checkouts and marks late owning release as :retired-on-close
      (let [st (atom {:free {} :in-use {} :all #{} :closed? false :swept? true})
            live-c (checkout! st "alice" :none :read-write)]
        (swap! st assoc :closed? true)
        (is (= :sandbox-closed
               (try
                 (checkout! st "alice" :none :read-write)
                 :unexpected
                 (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
        (is (= :retired-on-close (release! st :none :read-write live-c)))
        (is (not (contains? (:all @st) (:profile live-c)))))))

  (testing "P1-6: Win32 resolve-application-name does not leak host JVM PATH/CWD, rejects drive-relative paths, and matches serialized PATH order"
    (h/with-temp-dir
      (fn [dir]
        (let [win32 (load-anonymous-module win32-file)
              build-cfg (:build-run-config win32)
              d1 (io/file dir "path-one")
              d2 (io/file dir "path-two")
              _ (.mkdirs d1)
              _ (.mkdirs d2)
              exe1 (io/file d1 "tool.exe")
              exe2 (io/file d2 "tool.exe")
              _ (spit exe1 "one")
              _ (spit exe2 "two")
              cfg-empty-path (build-cfg {:command ["sh"]
                                         :env {"PATH" ""}
                                         :policy :enforce
                                         :sandbox {}}
                                        "Cordis.Sandbox.Off.0123456789ab.42.11111111")
              cfg-unresolved-py (build-cfg {:command ["python.exe"]
                                            :env {"PATH" ""}
                                            :policy :enforce
                                            :sandbox {}}
                                           "Cordis.Sandbox.Off.0123456789ab.42.11111111")
              cfg-drive-rel (build-cfg {:command ["C:relative.exe"]
                                        :cwd (.getAbsolutePath dir)
                                        :env {"PATH" ""}
                                        :policy :enforce
                                        :sandbox {}}
                                       "Cordis.Sandbox.Off.0123456789ab.42.11111111")
              ;; "Path" sorts after "PATH" lexicographically, so BOTH sorted-dedup-env and
              ;; resolve-application-name must select d2 ("Path")!
              cfg-dup-path (build-cfg {:command ["tool"]
                                       :env {"PATH" (.getAbsolutePath d1)
                                             "Path" (.getAbsolutePath d2)}
                                       :policy :enforce
                                       :sandbox {}}
                                      "Cordis.Sandbox.Off.0123456789ab.42.11111111")]
          (is (nil? (:app cfg-empty-path))
              "Intentionally empty child PATH must not fall back to host JVM PATH")
          (is (nil? (:app cfg-unresolved-py))
              "Unresolved bare python.exe must not probe JVM CWD via venv fallback")
          (is (nil? (:app cfg-drive-rel))
              "Drive-relative Windows path C:relative.exe must NOT be treated as absolute")
          (is (= (.getCanonicalPath exe2) (:app cfg-dup-path))
              "Mixed-case duplicate PATH/Path lookup must match sorted-dedup-env winning order")
          (is (= [["Path" (.getAbsolutePath d2)]] (:env cfg-dup-path)))))))

  (testing "R2: bounded :helper-executables + macOS pyvenv.cfg home inference (fail-closed on denied workspace & preserving Windows primary image)"
    (h/with-temp-dir
      (fn [dir]
        (let [core (load-anonymous-module core-file)
              macos (:macos core)
              win32 (:win32 core)
              norm (:normalize-policy core)
              ws (io/file dir "denied-ws")
              base-home (io/file dir "py-base-home")
              base-py (io/file base-home "python3")
              unrelated-home (io/file dir "unrelated-decoy-home")
              unrelated-py (io/file unrelated-home "python3")
              empty-home (io/file dir "unrelated-empty-home")
              venv-dir (io/file dir "venv")
              venv-bin (io/file venv-dir "bin")
              venv-py (io/file venv-bin "python3")
              bad-venv (io/file dir "bad-venv")
              bad-bin (io/file bad-venv "bin")
              bad-py (io/file bad-bin "python3")
              empty-venv (io/file dir "empty-home-venv")
              empty-bin (io/file empty-venv "bin")
              empty-py (io/file empty-bin "python3")
              stub-venv (io/file dir "non-symlink-stub-venv")
              stub-bin (io/file stub-venv "bin")
              stub-py (io/file stub-bin "python3")
              _ (doseq [d [ws base-home unrelated-home empty-home venv-bin bad-bin empty-bin stub-bin]] (.mkdirs ^File d))
              _ (spit base-py "#!/bin/sh\n")
              _ (.setExecutable base-py true)
              _ (spit unrelated-py "#!/bin/sh\n")
              _ (.setExecutable unrelated-py true)
              _ (spit (io/file venv-dir "pyvenv.cfg") (str "home = " (.getCanonicalPath base-home) "\n"))
              _ (spit bad-py "#!/bin/sh\n")
              _ (.setExecutable bad-py true)
              _ (spit (io/file bad-venv "pyvenv.cfg") (str "home = " (.getCanonicalPath ws) "\n"))
              _ (spit empty-py "#!/bin/sh\n")
              _ (.setExecutable empty-py true)
              _ (spit (io/file empty-venv "pyvenv.cfg") (str "home = " (.getCanonicalPath empty-home) "\n"))
              ;; Non-symlink launcher claiming an unrelated directory (even one containing a python3 file!)
              _ (spit stub-py "#!/bin/sh\n")
              _ (.setExecutable stub-py true)
              _ (spit (io/file stub-venv "pyvenv.cfg") (str "home = " (.getCanonicalPath unrelated-home) "\n"))]
          ;; Reject :helper-executables without :allow-subprocesses? true
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"allow-subprocesses"
                                (norm {:command ["/bin/sh"]
                                       :sandbox {:allow-subprocesses? false
                                                 :helper-executables [(.getPath base-py)]}}
                                      :enforce)))
          ;; Reject > 16 helper executables boundedly (even an infinite lazy seq!) and reject nil entries
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Too many :helper-executables"
                                (norm {:command ["/bin/sh"]
                                       :sandbox {:allow-subprocesses? true
                                                 :helper-executables (repeat "/bin/sh")}}
                                      :enforce)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Nil entry not allowed"
                                (norm {:command ["/bin/sh"]
                                       :sandbox {:allow-subprocesses? true
                                                 :helper-executables ["/bin/sh" nil]}}
                                      :enforce)))
          ;; macOS: symlinked PEP-405 venv infers venv root + verified python home, while denied-ws home,
          ;; empty home, AND non-symlink stub claiming unrelated-home receive NO grant
          (when (macos?)
            ;; Create symlink strictly inside macos? guard for Windows portability.
            (Files/createSymbolicLink (.toPath venv-py) (.toPath base-py) (make-array FileAttribute 0))
            (let [spec (norm {:command ["/bin/sh" "-c" "true"]
                              :workspace-root (.getCanonicalPath ws)
                              :sandbox {:workspace-access :none
                                        :allow-subprocesses? true
                                        :helper-executables [(.getPath venv-py) (.getPath bad-py)
                                                             (.getPath empty-py) (.getPath stub-py)]}}
                             :enforce)
                  {:keys [params]} ((:build-profile macos) spec)
                  param-vals (set (vals params))]
              (is (contains? param-vals (.getCanonicalPath venv-dir)))
              (is (contains? param-vals (.getCanonicalPath base-home)))
              (is (not (contains? param-vals (.getCanonicalPath empty-home)))
                  "Unrelated/empty pyvenv.cfg home directory must receive NO grant")
              (is (not (contains? param-vals (.getCanonicalPath unrelated-home)))
                  "Non-symlink launcher must NOT grant an unrelated directory even if it contains python3")
              (is (not-any? #(str/starts-with? (str %) (.getCanonicalPath ws))
                            (vals (dissoc params "DENIED_WS_ROOT")))
                  "Untrusted pyvenv.cfg home overlapping denied workspace must never receive a grant")))
          ;; Windows: primary python.exe under denied root fails closed BEFORE reading pyvenv.cfg,
          ;; helper python.exe under denied root contributes NO external home, nonexistent helper
          ;; contributes NO parent RX, and valid helper NEVER changes primary :app or __PYVENV_LAUNCHER__
          (let [primary-exe (io/file dir "node.exe")
                ok-helper-dir (io/file dir "ok-helper-dir")
                ok-helper-exe (io/file ok-helper-dir "tool.exe")
                ext-home (io/file dir "ext-win-py-home")
                ext-py-exe (io/file ext-home "python.exe")
                denied-venv (io/file ws "win-venv")
                denied-scripts (io/file denied-venv "Scripts")
                denied-py-exe (io/file denied-scripts "python.exe")
                missing-dir (io/file dir "missing-helper-parent")
                missing-exe (io/file missing-dir "ghost.exe")
                _ (doseq [d [ok-helper-dir ext-home denied-scripts missing-dir]] (.mkdirs ^File d))
                _ (spit primary-exe "stub")
                _ (spit ok-helper-exe "stub")
                _ (spit ext-py-exe "stub")
                _ (spit denied-py-exe "stub")
                _ (spit (io/file denied-venv "pyvenv.cfg")
                        (str "home = " (.getCanonicalPath ext-home) "\n"))
                cfg ((:build-run-config win32)
                     {:command [(.getAbsolutePath primary-exe) "worker.mjs"]
                      :workspace-root (.getCanonicalPath ws)
                      :env {}
                      :policy :enforce
                      :sandbox {:workspace-access :none
                                :denied-workspace-root (.getCanonicalPath ws)
                                :allow-subprocesses? true
                                :helper-executables [(.getCanonicalPath denied-py-exe)
                                                     (.getAbsolutePath missing-exe)
                                                     (.getCanonicalPath ok-helper-exe)]}}
                     "Cordis.Sandbox.Off.0123456789ab.42.22222222")
                all-grants (set (concat (:grant-rx cfg) (:grant-rwx cfg) (:grant-rw cfg) (:grant-r cfg)))]
            (is (= (.getCanonicalPath primary-exe) (:app cfg)))
            (is (not-any? #(= "__PYVENV_LAUNCHER__" (first %)) (:env cfg)))
            (is (not (contains? all-grants (.getCanonicalPath ext-home)))
                "Windows helper python.exe under denied root must NOT contribute external pyvenv.cfg home")
            (is (not (contains? all-grants (.getCanonicalPath missing-dir)))
                "Nonexistent Windows helper executable must NOT contribute its parent directory for RX")
            ;; Primary python.exe under denied root MUST fail closed before consulting pyvenv.cfg
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"overlaps denied :workspace-root"
                                  ((:build-run-config win32)
                                   {:command [(.getCanonicalPath denied-py-exe) "-c" "pass"]
                                    :workspace-root (.getCanonicalPath ws)
                                    :env {}
                                    :policy :enforce
                                    :sandbox {:workspace-access :none
                                              :denied-workspace-root (.getCanonicalPath ws)}}
                                   "Cordis.Sandbox.Off.0123456789ab.42.33333333"))
                "Windows primary python.exe under denied root must fail closed before reading pyvenv.cfg")))))))

// The page owns storage and export even after the Wasm runtime terminates.
globalThis.JNativeReports = (() => {
    function connect(name) {
        return new Promise((resolve, reject) => {
            const request = indexedDB.open('jnative-reports/' + name, 1);
            request.onupgradeneeded = () => request.result.createObjectStore('reports', {keyPath: 'reportId'});
            request.onsuccess = () => resolve(request.result);
            request.onerror = () => reject(request.error);
        });
    }

    async function transaction(database, mode, operation) {
        const db = await database;
        return new Promise((resolve, reject) => {
            const tx = db.transaction('reports', mode);
            const request = operation(tx.objectStore('reports'));
            tx.oncomplete = () => resolve(request.result);
            tx.onabort = () => reject(tx.error);
            tx.onerror = () => reject(tx.error);
        });
    }

    function snapshot(packet, build) {
        const raw = packet.stack.split('\n').slice(0, 65);
        const frames = [];
        for (const line of raw) {
            const match = /wasm-function\[(\d+)\](?::(0x[\da-f]+))?(?:\)?$)/i.exec(line.trim());
            if (match) {
                frames.push({type: 'wasm', module: build.wasm, index: Number(match[1]), fileOffset: match[2]});
            } else if (line.trim()) {
                const detail = line.replace(/(?:https?|blob):\S+?(?=:\d+:\d+\)?$|\s|$)/g, '<script>');
                frames.push({type: 'browser', detail: detail.trim().slice(0, 512)});
            }
        }
        const sourceSite = (file, line) => file ? {file: file.replaceAll('\\', '/').replace(/^\.\//, ''), line} : undefined;
        return {schema: 2, target: 'web', buildId: packet.buildId || build.id, reportId: packet.reportId,
            created: new Date().toISOString(), event: packet.event, captureSite: packet.captureSite,
            message: packet.message, threadName: packet.threadName, module: build.wasm,
            sha256: build.wasmHash, loaderSha256: build.loaderHash, frames, managedFrames: packet.managed || [],
            construction: sourceSite(packet.file, packet.line),
            faultSite: sourceSite(packet.faultSite?.file, packet.faultSite?.line),
            status: raw.length === 65 ? 'truncated' : frames.some(f => f.fileOffset) ? 'captured' : 'partial'};
    }

    function open(build, onChange) {
        const reports = new Map();
        const database = connect(build.wasm);
        let persistent = true;
        const ready = transaction(database, 'readonly', store => store.getAll()).then(saved => {
            for (const report of saved) reports.set(report.reportId, report);
        }).catch(() => { persistent = false; });
        const run = crypto.randomUUID();
        const channel = new BroadcastChannel('jnative-' + run);
        let writes = ready;
        function receive(packet) {
            writes = writes.then(async () => {
                const next = snapshot(packet, build);
                const previous = reports.get(next.reportId);
                const score = report => Number(!!report.faultSite) * 512 + report.frames.filter(f => f.type === 'wasm').length * 4
                    + Number(report.captureSite === 'fault') + Number(report.threadName !== 'browser');
                if (previous && score(previous) >= score(next)) return;
                reports.set(next.reportId, next);
                try {
                    await transaction(database, 'readwrite', store => store.put(next));
                } catch { persistent = false; }
                onChange();
            });
        }
        channel.onmessage = e => receive(e.data);
        function download(id) {
            const report = reports.get(id);
            if (!report) return;
            const url = URL.createObjectURL(new Blob([JSON.stringify(report, null, 2)], {type: 'application/json'}));
            const anchor = document.createElement('a');
            anchor.href = url;
            anchor.download = 'jnative-' + id + '.json';
            anchor.click();
            setTimeout(() => URL.revokeObjectURL(url), 1000);
        }
        async function start(args, output) {
            const integrity = hex => 'sha256-' + btoa(String.fromCharCode(...hex.match(/../g).map(v => parseInt(v, 16))));
            try {
                const response = await fetch(build.wasm, {integrity: integrity(build.wasmHash)});
                if (!response.ok) throw new Error('Could not load ' + build.wasm);
                const compiled = await WebAssembly.compileStreaming(response);
                const host = globalThis.Module || {};
                globalThis.Module = {...host, arguments: args, print: host.print || output, printErr: host.printErr || output,
                    instantiateWasm(imports, loaded) { loaded(new WebAssembly.Instance(compiled, imports), compiled); }};
                const script = document.createElement('script');
                const url = new URL(build.loader, location.href);
                if (build.capture) url.searchParams.set('jnativeRun', run);
                script.src = url.href;
                script.integrity = integrity(build.loaderHash);
                script.onerror = () => startupFailure('Could not load the matching ' + build.loader);
                document.head.appendChild(script);
            } catch (error) { startupFailure(error.message); }
            function startupFailure(message) {
                output(message);
                if (build.capture) receive({event: 'crash', captureSite: 'startup', reportId: run,
                    threadName: 'browser', message, stack: ''});
            }
        }
        return {ready, start, download, get persistent() { return persistent; },
            list: () => [...reports.values()].sort((a, b) => b.created.localeCompare(a.created))};
    }
    return {open};
})();

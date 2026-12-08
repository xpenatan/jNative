// This file runs in the loader and in each pthread, before application entry.
(() => {
    const worker = typeof WorkerGlobalScope !== 'undefined' && self instanceof WorkerGlobalScope;
    const source = worker ? self.location.href : globalThis.document?.currentScript?.src;
    if (!source) return;
    const run = new URL(source).searchParams.get('jnativeRun');
    if (!run) return;
    const channel = new BroadcastChannel('jnative-' + run);
    const fatalId = run;
    globalThis.jnativeCapture = (event, message, stack, captureSite, name, file, line, managed) => {
        const fatal = event === 'crash';
        channel.postMessage({
            reportId: fatal ? fatalId : crypto.randomUUID(),
            buildId: globalThis.jnativeBuild,
            event, captureSite, file, line, managed, faultSite: fatal && captureSite === 'fault' ? globalThis.jnativeTrapSite : undefined,
            message: String(message).slice(0, 2048),
            stack: String(stack || '').slice(0, 16384),
            threadName: (name || globalThis.jnativeThread || (worker ? 'worker' : 'browser')).slice(0, 256)
        });
    };
    addEventListener('error', e => {
        globalThis.jnativeCapture('crash', e.message, e.error?.stack, 'fault');
    });
    addEventListener('unhandledrejection', e => {
        globalThis.jnativeCapture('crash', e.reason?.message || e.reason, e.reason?.stack, 'unhandled-rejection');
    });
    const previous = Module['onAbort'];
    Module['onAbort'] = reason => {
        globalThis.jnativeCapture('crash', reason, new Error().stack, 'abort');
        previous?.(reason);
    };
})();

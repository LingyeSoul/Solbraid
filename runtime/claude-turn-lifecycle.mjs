// An interrupt acknowledgement does not guarantee a final SDK result. Keep the
// wait bounded, and terminate only the query that was active when cancelled.
export async function interruptClaudeTurn(session, {closeSession, onClosed, acknowledgementMs = 5000, graceMs = 2000}) {
  if (!session.busy || session.closed) return {};
  const finished = session.turnFinished;
  session.interruptedTurn = true;
  const stillRunning = () => session.busy && !session.closed && session.turnFinished === finished;
  const bounded = async (promise, timeoutMs) => {
    let timer;
    try { return await Promise.race([promise, new Promise(resolve => { timer = setTimeout(() => resolve(false), timeoutMs); })]); }
    finally { clearTimeout(timer); }
  };
  let acknowledged = false;
  let stillQueued = [];
  try {
    if (session.query?.interrupt) {
      const receipt = await bounded(
        Promise.resolve().then(() => session.query.interrupt({cancelQueued: true})).then(res => ({ok: true, res})),
        acknowledgementMs,
      );
      if (receipt && receipt.ok) {
        acknowledged = true;
        if (Array.isArray(receipt.res?.still_queued)) stillQueued = receipt.res.still_queued;
      }
    } else if (session.remoteTransport?.interrupt) {
      acknowledged = await bounded(Promise.resolve().then(() => session.remoteTransport.interrupt()).then(Boolean), acknowledgementMs);
    }
  } catch { /* Closing the query below also handles a failed control channel. */ }
  if (acknowledged && stillRunning()) await bounded(finished, graceMs);
  if (session.remoteTransport && (stillRunning() || session.closed)) {
    throw new Error("远端 Claude 回合中断未确认，请核对远端状态后重试");
  }
  if (stillRunning()) {
    closeSession(session);
    onClosed(session);
    return {interrupted: true, closed: true, ...(stillQueued.length ? {stillQueued} : {})};
  }
  return {interrupted: true, ...(stillQueued.length ? {stillQueued} : {})};
}

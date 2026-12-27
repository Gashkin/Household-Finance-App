import { useEffect, useState } from "react";
import { ledger, type ActivityRow, type LedgerAccount } from "../api/ledger";

type Receipt = {
  id: string;
  label: string;
  revision: number;
  savedAt: string;
  undoUntil: string | null;
  source: {
    filename: string | null;
    profile: string;
    digest: string;
    layout: {name: string; headers: string[]} | null;
    mapping: {sheet: number; header: number; reference: number; date: number; description: number; amount: number} | null;
  };
  rows: {
    line: number; originalDate: string; originalDescription: string;
    balance: string | null; normalized: ActivityRow; approved: ActivityRow;
  }[];
};
type Batch = {
  receipt: Receipt; reversed: boolean; version: number; retained: boolean; pinned: boolean;
  expiresAt: string | null; lastBackup: string | null; backupCount: number;
};
type Props = {
  account: LedgerAccount;
  run: (action: () => Promise<void>) => Promise<void>;
  refresh: () => Promise<void>;
  notify: (message: string) => void;
};

function ImportBatch({batch, account, run, refresh, notify}: Props & {batch: Batch}) {
  const [password, setPassword] = useState("");
  const [reason, setReason] = useState("");
  const {receipt, retained, pinned} = batch;
  const {source} = receipt;
  const path = "/accounts/" + account.id + "/imports/" + receipt.id;
  const canUndo = !batch.reversed && receipt.undoUntil && receipt.revision === account.revision
    && Date.parse(receipt.undoUntil) > Date.now() && !account.reconciled;
  function manage(action: string) {
    if (action === "DELETE" && !window.confirm("Delete this encrypted original? Reviewed evidence and older backups will remain.")) return;
    void run(async () => {
      try {
        const {data} = await ledger<{data: string | null}>(path + "/original", {
          action, version: batch.version, password: action === "DOWNLOAD" ? password : null,
        });
        if (data) {
          const url = URL.createObjectURL(new Blob([Uint8Array.from(atob(data), c => c.charCodeAt(0))],
            {type: "application/octet-stream"}));
          const link = document.createElement("a");
          link.href = url;
          link.download = source.filename || "pasted-activity.csv";
          link.click();
          setTimeout(() => URL.revokeObjectURL(url), 30000);
        }
        await refresh();
        notify(data ? "Original downloaded. Protect the unencrypted local copy." : "Original retention updated.");
      } finally { setPassword(""); }
    });
  }
  return <details className="import-batch">
    <summary>{receipt.label} · {receipt.rows.length} saved · {new Date(receipt.savedAt).toLocaleString()}
      {batch.reversed ? " · Undone" : retained ? pinned ? " · Pinned" : " · Encrypted original" : ""}</summary>
    <p>{source.filename || "Text import"} · {source.profile}<br/>Batch {receipt.id}<br/>SHA-256 {source.digest}</p>
    {source.mapping && source.layout && <p>Sheet {source.mapping.sheet} · {source.layout.name} · header row {source.mapping.header}.
      {" "}Reference, date, description and EUR columns {source.mapping.reference}, {source.mapping.date}, {source.mapping.description}, {source.mapping.amount}
      {" "}({source.layout.headers.join(" · ")})</p>}
    {canUndo && <form onSubmit={e => {
      e.preventDefault();
      if (!window.confirm("Undo all entries added by this workbook batch? Its receipt remains.")) return;
      void run(async () => {
        await ledger(path + "/undo", {revision: account.revision, reason});
        await refresh();
        notify("Workbook load undone. Preview the sheet again before reloading it.");
      });
    }}>
      <label>Reason for undo<input required value={reason} maxLength={200} onChange={e => setReason(e.target.value)}/></label>
      <button>Undo workbook load</button> Available until {new Date(receipt.undoUntil!).toLocaleTimeString()} if unchanged and unused.
    </form>}
    {retained ? <div>
      <p>{pinned ? "Pinned until unpinned or deleted." : "Original expires " + new Date(batch.expiresAt!).toLocaleString()}
        {" "}Encrypted backup inclusions {batch.backupCount}{batch.lastBackup && " · Last " + new Date(batch.lastBackup).toLocaleString()}</p>
      <button type="button" onClick={() => manage(pinned ? "UNPIN" : "PIN")}>{pinned ? "Unpin for 30 days" : "Pin original"}</button>
      <button type="button" onClick={() => manage("DELETE")}>Delete original</button>
      <label>Original passphrase<input type="password" autoComplete="off" maxLength={256} value={password}
        onChange={e => setPassword(e.target.value)} /></label>
      <button type="button" disabled={password.length < 16} onClick={() => manage("DOWNLOAD")}>Download decrypted original</button>
    </div> : <p>No original available. Deletion or expiry leaves previous backups unchanged.</p>}
    <details><summary>Compare source and approved rows</summary>
      {receipt.rows.map(r => <article key={r.line}>
        <strong>Source row {r.line}</strong>
        <p className="source-text">{r.originalDate} · {r.originalDescription} · €{r.normalized.amountEuro}
          {r.balance && " · Balance €" + r.balance}</p>
        <p>Approved {r.approved.date} · {r.approved.description} · €{r.approved.amountEuro} · {r.approved.status} · {r.approved.kind}
          <br/>{r.approved.reference}</p>
      </article>)}
    </details>
  </details>;
}

export default function ImportHistory(props: Props) {
  const {account, refresh, run, notify} = props;
  const [list, setList] = useState<Batch[]>([]);
  const [error, setError] = useState("");
  const [version, setVersion] = useState(0);
  const [name, setName] = useState(account.name);
  const [reason, setReason] = useState("");
  useEffect(() => {
    let current = true;
    setError("");
    ledger<Batch[]>("/accounts/" + account.id + "/imports")
      .then(rows => { if (current) setList(rows); })
      .catch(e => { if (current) setError(e.message); });
    return () => { current = false; };
  }, [account.id, account.revision, version]);
  return <>
    <details className="ledger-card">
      <summary>Rename this account</summary>
      <form className="ledger-form" onSubmit={e => {
        e.preventDefault();
        void run(async () => {
          await ledger("/accounts/" + account.id + "/name", {revision: account.revision, name, reason}, "PUT");
          setReason("");
          await refresh();
          notify("Account renamed. Existing activity and links kept the same account ID.");
        });
      }}>
        <label>New account name<input required value={name} maxLength={80} onChange={e => setName(e.target.value)}/></label>
        <label>Reason for rename<input required value={reason} maxLength={200} onChange={e => setReason(e.target.value)}/></label>
        <button disabled={name.trim() === account.name}>Save account name</button>
      </form>
    </details>
    <details className="ledger-card import-history" onToggle={e => { if (e.currentTarget.open) setVersion(v => v + 1); }}>
      <summary>Import history and originals ({list.length})</summary>
      <p>Only you can see these receipts here. Workbook loads can be undone for ten minutes before reconciliation, changes or links.</p>
      <button type="button" onClick={() => setVersion(v => v + 1)}>Refresh import history</button>
      {error && <p role="alert">{error}</p>}
      {list.map(batch => <ImportBatch key={batch.receipt.id} {...props} batch={batch}
        refresh={async () => {setVersion(v => v+1); await refresh();}}/>)}
    </details>
  </>;
}

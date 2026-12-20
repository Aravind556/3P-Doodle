import { useEffect, useState } from 'react';
import { useToast } from '../Toast';
import { deleteStencil, listStencils, loadStencil } from '../../lib/savedStencils';
import type { SavedStencilList } from '../../lib/savedStencils';
import type { SketchResult } from '../../lib/stencil';
import { PlusIcon, TrashIcon } from './icons';
import './StencilPanel.css';

interface Props {
    token: string;
    onChoose: (sketch: SketchResult) => void;
    onCreate: () => void;
}

/** The user's saved stencils. Choosing one loads its lines, so it can be sized and placed. */
export function StencilPanel({ token, onChoose, onCreate }: Props) {
    const toast = useToast();
    const [list, setList] = useState<SavedStencilList | null>(null);
    const [failed, setFailed] = useState(false);
    const [attempt, setAttempt] = useState(0);
    const [busyId, setBusyId] = useState<string | null>(null);
    const [confirmId, setConfirmId] = useState<string | null>(null);

    useEffect(() => {
        const controller = new AbortController();
        listStencils(token, controller.signal)
            .then((l) => { if (!controller.signal.aborted) { setList(l); setFailed(false); } })
            .catch((e) => {
                if (controller.signal.aborted) return;
                setFailed(true);
                toast.showError(e);
            });
        return () => controller.abort();
    }, [attempt, token, toast]);

    const choose = async (id: string) => {
        setBusyId(id);
        try {
            onChoose((await loadStencil(token, id)).sketch);
        } catch (e) {
            toast.showError(e);
            setBusyId(null);
        }
    };

    const remove = async (id: string) => {
        setBusyId(id);
        try {
            await deleteStencil(token, id);
            setList((l) => l && { ...l, stencils: l.stencils.filter((s) => s.id !== id) });
        } catch (e) {
            toast.showError(e);
        } finally {
            setBusyId(null);
            setConfirmId(null);
        }
    };

    return (
        <section className="wb-island stencil-panel" aria-label="My stencils">
            <header>
                <h2>My stencils</h2>
                {list && <span>{list.stencils.length} of {list.max}</span>}
                <button className="wb-btn" onClick={onCreate}><PlusIcon /> New</button>
            </header>

            {!list && !failed && <p>Loading…</p>}
            {!list && failed && <p>Your stencils couldn’t be loaded. <button className="wb-btn" onClick={() => { setFailed(false); setAttempt((n) => n + 1); }}>Try again</button></p>}
            {list?.stencils.length === 0 && <p>No stencils yet. Make one from a photo and it will be kept here.</p>}

            {list && list.stencils.length > 0 && (
                <ul>
                    {list.stencils.map((s) => {
                        const made = new Date(s.createdAt).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' });
                        return (
                            <li key={s.id}>
                                <button className="stencil-card" title={`Made ${made}`} aria-label={`Place the stencil made ${made}`} disabled={busyId !== null} onClick={() => void choose(s.id)}>
                                    <img src={s.preview} alt="" draggable={false} />
                                </button>
                                {confirmId === s.id ? (
                                    <div className="stencil-card-confirm">
                                        <button className="wb-btn wb-btn-danger" disabled={busyId !== null} onClick={() => void remove(s.id)}>Delete</button>
                                        <button className="wb-btn" disabled={busyId !== null} onClick={() => setConfirmId(null)}>Keep</button>
                                    </div>
                                ) : (
                                    <button className="stencil-card-delete" title="Delete" aria-label={`Delete the stencil made ${made}`} disabled={busyId !== null} onClick={() => setConfirmId(s.id)}><TrashIcon /></button>
                                )}
                            </li>
                        );
                    })}
                </ul>
            )}
        </section>
    );
}

import { useLayoutEffect, useRef, type ReactNode } from "react";

// A native modal makes the rest of the workspace inert and restores the opener
// on close. Leave scrolling inside the dialog, including in short viewports.
export default function WorkspaceDialog({ label, labelledBy, children, onClose, dismissOutside = true }: {
  label?: string;
  labelledBy?: string;
  children: ReactNode;
  onClose?: () => void;
  dismissOutside?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  return (
    <dialog
      ref={ref}
      className="workspace-dialog"
      aria-label={label}
      aria-labelledby={labelledBy}
      onCancel={event => { event.preventDefault(); onClose?.(); }}
      onClick={event => { if (dismissOutside && event.target === event.currentTarget) onClose?.(); }}
    >
      {children}
    </dialog>
  );
}

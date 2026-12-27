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
      onFocus={event => {
        const field = event.target;
        if (!field.matches("textarea:focus-visible, input:focus-visible, select:focus-visible")) return;
        // Native focus can reveal just the caret inside a nested scrolling panel.
        const panel = event.currentTarget.firstElementChild?.getBoundingClientRect();
        const bounds = field.getBoundingClientRect();
        if (panel && (bounds.top < Math.max(0, panel.top) + 8 ||
          bounds.bottom > Math.min(window.innerHeight, panel.bottom) - 8)) {
          field.scrollIntoView({ block: "center", inline: "nearest" });
        }
      }}
      onCancel={event => { event.preventDefault(); onClose?.(); }}
      onClick={event => { if (dismissOutside && event.target === event.currentTarget) onClose?.(); }}
    >
      {children}
    </dialog>
  );
}

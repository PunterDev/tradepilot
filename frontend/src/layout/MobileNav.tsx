import { useEffect, useState } from "react";
import { NavLink, useLocation } from "react-router-dom";
import WorkspaceDialog from "../components/WorkspaceDialog";
import type { NavItem } from "./SidebarNav";

export default function MobileNav({ items }: { items: NavItem[] }) {
  const [open, setOpen] = useState(false);
  const { pathname } = useLocation();
  const current = items.find(item => item.to === pathname);
  useEffect(() => {
    if (!open) return;
    const desktop = window.matchMedia("(min-width: 861px)");
    const closeOnResize = () => { if (desktop.matches) setOpen(false); };
    desktop.addEventListener("change", closeOnResize);
    return () => desktop.removeEventListener("change", closeOnResize);
  }, [open]);

  return (
    <div className="tradepilot-mobile-nav">
      <button type="button" className="tradepilot-mobile-toggle" aria-haspopup="dialog"
        aria-expanded={open} onClick={() => setOpen(true)}>
        <svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true">
          <path d="M2 5h16M2 10h16M2 15h16" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
        </svg>
        Menu
      </button>
      <strong>{current?.label ?? "TradePilot"}</strong>
      {open && (
        <WorkspaceDialog label="Workspace menu" onClose={() => setOpen(false)}>
          <nav className="workspace-links" aria-label="Workspace">
            <header><strong>TradePilot Coach</strong>
              <button type="button" onClick={() => setOpen(false)}>Close</button>
            </header>
            {items.map(item => (
              <NavLink key={item.to} to={item.to} end onClick={() => setOpen(false)}>
                {item.label}{item.locked && <small>PRO</small>}
              </NavLink>
            ))}
          </nav>
        </WorkspaceDialog>
      )}
    </div>
  );
}

import { Link } from "react-router-dom";

export default function SupportLinks({ billing = false }: { billing?: boolean }) {
  return (
    <nav aria-label="Help and policies" style={{
      display: "flex", flexWrap: "wrap", gap: "4px 18px", marginTop: 18,
      borderTop: "1px solid #334155", paddingTop: 12, fontSize: 14,
    }}>
      {[
        ["/contact", billing ? "Contact billing support" : "Contact support"],
        ["/privacy", "Privacy policy"],
        ["/terms", "Terms and trading risks"],
      ].map(([to, label]) => (
        <Link key={to} to={to} style={{ color: "#5eead4", paddingBlock: 10, textUnderlineOffset: 4 }}>
          {label}
        </Link>
      ))}
    </nav>
  );
}

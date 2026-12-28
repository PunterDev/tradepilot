import React from "react";
import ReactDOM from "react-dom/client";
import { HelmetProvider } from "react-helmet-async";
import App from "./App";
import "./styles.css";
import "./responsive.css";

const root = document.getElementById("root")!;
// createRoot replaces the prerendered body. Release its SEO tags too, so
// Helmet owns one set of metadata across subsequent client navigations.
if (root.hasChildNodes()) {
  document.head.querySelectorAll(
    'title, link[rel="canonical"], meta[name="description"], meta[name="robots"], ' +
    'meta[property^="og:"], meta[name^="twitter:"], script[type="application/ld+json"]'
  ).forEach(tag => tag.remove());
}

ReactDOM.createRoot(root).render(
  <React.StrictMode>
    <HelmetProvider>
      <App />
    </HelmetProvider>
  </React.StrictMode>
);

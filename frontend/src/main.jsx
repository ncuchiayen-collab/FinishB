import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import App from "./App.jsx";
import "./mockup.css"; // 取自簽可 Mockup 的樣式，畫面以它為準

createRoot(document.getElementById("root")).render(
  <StrictMode>
    <App />
  </StrictMode>
);

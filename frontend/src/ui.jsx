export const Card = ({ title, children }) => (
  <section className="card">
    <h2>{title}</h2>
    {children}
  </section>
);

export const Table = ({ heads, rows }) =>
  rows.length ? (
    <div className="scroll">
      <table>
        <thead><tr>{heads.map((h) => <th key={h}>{h}</th>)}</tr></thead>
        <tbody>{rows}</tbody>
      </table>
    </div>
  ) : (
    <p className="muted">目前沒有資料。</p>
  );

export const ExpiryTag = ({ days }) =>
  days < 0 ? <span className="tag red">已過期 {-days} 天</span>
    : <span className={`tag ${days <= 30 ? "red" : "amber"}`}>剩 {days} 天</span>;

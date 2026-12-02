/**
 * rikkaST 桥接层：Tavern Helper 产物里的 `../scripts/group-chats.js` → 我们的 `st-compat/group-chats.js`。
 *
 * 约束：本文件只做 re-export，**不写任何逻辑**。所有行为在 st-compat 里。
 */
export * from '../st-compat/group-chats.js';

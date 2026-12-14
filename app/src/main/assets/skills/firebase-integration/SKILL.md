---
name: firebase-integration
description: Integrates Firebase Auth and Firestore with secure firestore.rules, RBAC, and real-time listeners.
triggers: firebase, firestore, auth, login, rbac, rules, persistent database
---

# Firebase & Firestore Integration Skill
1. Initialize Firebase client cleanly from config without exposing admin service accounts.
2. Write strict 'firestore.rules' enforcing 'request.auth != null', ownership checks ('request.auth.uid == resource.data.userId'), and role validation.
3. Use real-time 'onSnapshot' or async Firestore queries with proper error handling.

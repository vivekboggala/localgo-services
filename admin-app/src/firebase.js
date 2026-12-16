import { initializeApp } from "firebase/app";
import { getAuth, connectAuthEmulator } from "firebase/auth";
import { getFirestore, connectFirestoreEmulator } from "firebase/firestore";

const firebaseConfig = {
  apiKey: import.meta.env.VITE_FIREBASE_API_KEY || "AIzaSyDZnZ3M5q3i1VbZuTjA-ce4nTHZx2QD944",
  authDomain: import.meta.env.VITE_FIREBASE_AUTH_DOMAIN || "localgo-824dd.firebaseapp.com",
  projectId: import.meta.env.VITE_FIREBASE_PROJECT_ID || "localgo-824dd",
  storageBucket: import.meta.env.VITE_FIREBASE_STORAGE_BUCKET || "localgo-824dd.firebasestorage.app",
  messagingSenderId: import.meta.env.VITE_FIREBASE_MESSAGING_SENDER_ID || "431999239336",
  appId: import.meta.env.VITE_FIREBASE_APP_ID || "1:431999239336:web:84913b54c04be102272e9d",
};

const app = initializeApp(firebaseConfig);
export const auth = getAuth(app);
export const db = getFirestore(app);

if (import.meta.env.VITE_USE_EMULATORS === "true") {
  connectAuthEmulator(auth, "http://127.0.0.1:9099", { disableWarnings: true });
  connectFirestoreEmulator(db, "127.0.0.1", 8080);
}

export default app;

import React, { createContext, useState, useEffect } from 'react';
import {
  signInWithEmailAndPassword,
  signOut,
  onAuthStateChanged,
} from 'firebase/auth';
import { auth } from '../firebase';
import api from '../api/axios';

export const AuthContext = createContext(null);

const mapFirebaseLoginError = (err) => {
  const code = err?.code || '';
  if (
    code === 'auth/invalid-credential' ||
    code === 'auth/wrong-password' ||
    code === 'auth/user-not-found' ||
    code === 'auth/invalid-email'
  ) {
    return 'Invalid email or password. Please try again.';
  }
  if (code === 'auth/too-many-requests') {
    return 'Too many failed login attempts. Please reset your password or try again later.';
  }
  return err?.response?.data?.message || err?.message || 'Sign in failed. Please try again.';
};

export const AuthProvider = ({ children }) => {
  const [user, setUser] = useState(() => {
    try {
      const saved = localStorage.getItem('localgo_user');
      return saved ? JSON.parse(saved) : null;
    } catch (e) {
      return null;
    }
  });

  const [firebaseUser, setFirebaseUser] = useState(null);

  const [loading, setLoading] = useState(true);

  const fetchProfile = async () => {
    try {
      const res = await api.get('/auth/me');
      if (res.data?.success) {
        setUser(res.data.data);
        localStorage.setItem('localgo_user', JSON.stringify(res.data.data));
        return res.data.data;
      }
    } catch (err) {
      if (err?.response?.status === 403 && err?.response?.data?.data?.code === 'PROFILE_INCOMPLETE') {
        const recErr = new Error('PROFILE_INCOMPLETE');
        recErr.code = 'PROFILE_INCOMPLETE';
        recErr.email = err.response.data.data.email || '';
        throw recErr;
      }
      console.warn('Failed to fetch user profile:', err);
    }
    return null;
  };

  useEffect(() => {
    const unsubscribe = onAuthStateChanged(auth, async (fbUser) => {
      if (fbUser) {
        setFirebaseUser(fbUser);
        try {
          await fbUser.getIdToken();
          localStorage.removeItem('localgo_token');
          const profile = await fetchProfile();
          if (profile && profile.emailVerified === false) {
            await signOut(auth);
            setUser(null);
            setFirebaseUser(null);
            localStorage.removeItem('localgo_token');
            localStorage.removeItem('localgo_user');
          }
        } catch (e) {
          console.warn('Error fetching token:', e);
        }
      } else {
        setUser(null);
        setFirebaseUser(null);
        localStorage.removeItem('localgo_token');
        localStorage.removeItem('localgo_user');
      }
      setLoading(false);
    });
    return () => unsubscribe();
  }, []);

  const login = async (email, password) => {
    try {
      const cred = await signInWithEmailAndPassword(auth, email.trim(), password);
      await cred.user.getIdToken();
      localStorage.removeItem('localgo_token');
      setFirebaseUser(cred.user);

      const profile = await fetchProfile();
      if (profile && profile.emailVerified === false) {
        await signOut(auth);
        setUser(null);
        setFirebaseUser(null);
        localStorage.removeItem('localgo_token');
        localStorage.removeItem('localgo_user');
        throw new Error('EMAIL_NOT_VERIFIED: Your email is not verified. Please verify using the 6-digit OTP code.');
      }

      if (!profile && !cred.user.emailVerified) {
        await signOut(auth);
        setUser(null);
        setFirebaseUser(null);
        localStorage.removeItem('localgo_token');
        localStorage.removeItem('localgo_user');
        throw new Error('EMAIL_NOT_VERIFIED: Your email is not verified. Please verify using the 6-digit OTP code.');
      }

      const resolvedUser = profile || { uid: cred.user.uid, email: cred.user.email, role: 'PROVIDER', emailVerified: true };
      if (resolvedUser.role !== 'PROVIDER') {
        await signOut(auth);
        setUser(null);
        setFirebaseUser(null);
        localStorage.removeItem('localgo_token');
        localStorage.removeItem('localgo_user');
        throw new Error(`This portal is for Service Providers only. Please sign in on the ${resolvedUser.role === 'ADMIN' ? 'Admin Console' : 'Customer'} website.`);
      }
      api.put('/provider/presence', { online: true, forceOnline: true }).catch(() => {});
      return resolvedUser;
    } catch (fbErr) {
      if (fbErr?.code === 'PROFILE_INCOMPLETE') {
        throw fbErr;
      }
      throw new Error(mapFirebaseLoginError(fbErr));
    }
  };

  const registerCustomer = async (formData) => {
    const res = await api.post('/auth/register', formData);
    if (!res.data?.success || !res.data?.data?.user) {
      throw new Error(res.data?.message || 'Registration failed.');
    }

    const cred = await signInWithEmailAndPassword(auth, formData.email.trim(), formData.password);
    await cred.user.getIdToken();
    localStorage.removeItem('localgo_token');
    setFirebaseUser(cred.user);

    const createdUser = res.data.data.user;
    setUser(createdUser);
    localStorage.setItem('localgo_user', JSON.stringify(createdUser));
    return createdUser;
  };

  const registerProvider = async (formData) => {
    const res = await api.post('/auth/register/provider', formData);
    if (!res.data?.success || !res.data?.data?.user) {
      throw new Error(res.data?.message || 'Provider registration failed.');
    }

    if (formData.password) {
      const cred = await signInWithEmailAndPassword(auth, formData.email.trim(), formData.password);
      await cred.user.getIdToken();
      localStorage.removeItem('localgo_token');
      setFirebaseUser(cred.user);
    } else if (auth.currentUser) {
      await auth.currentUser.getIdToken(true);
      setFirebaseUser(auth.currentUser);
    }

    const createdUser = res.data.data.user;
    setUser(createdUser);
    localStorage.setItem('localgo_user', JSON.stringify(createdUser));
    return createdUser;
  };

  const logout = async () => {
    if (!user || user.role === 'PROVIDER') {
      try {
        await api.put('/provider/presence', { online: false }, { timeout: 4000 });
      } catch (e) {}
    }
    try {
      await signOut(auth);
    } catch (e) {}
    setUser(null);
    setFirebaseUser(null);
    localStorage.removeItem('localgo_token');
    localStorage.removeItem('localgo_user');
  };

  return (
    <AuthContext.Provider
      value={{
        user,
        firebaseUser,
        loading,
        isAuthenticated: !!user,
        isCustomer: user?.role === 'CUSTOMER',
        isProvider: user?.role === 'PROVIDER',
        isAdmin: user?.role === 'ADMIN',
        login,
        registerCustomer,
        registerProvider,
        logout,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
};

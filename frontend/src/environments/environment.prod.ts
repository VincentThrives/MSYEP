export const environment = {
  production: true,
  // Live backend on Render. The Netlify site (msyep.in) is a separate origin, so calls go
  // straight to Render; its CORS allow-list must include the site's origin.
  apiBase: 'https://msyep.onrender.com/api/v1',
};

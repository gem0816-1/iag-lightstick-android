export default [
  { ignores: ['dist/**'] },
  {
    files: ['src/**/*.jsx', 'build.mjs'],
    languageOptions: {
      parserOptions: { ecmaFeatures: { jsx: true } },
      globals: {
        AbortController: 'readonly', Blob: 'readonly', URL: 'readonly',
        console: 'readonly', document: 'readonly', fetch: 'readonly', setTimeout: 'readonly',
      },
    },
    rules: {
      'eqeqeq': 'error',
      'no-eval': 'error',
      'no-undef': 'error',
      'no-unreachable': 'error',
      'no-unused-vars': ['error', { varsIgnorePattern: '^[A-Z]' }],
      'prefer-const': 'error',
    },
  },
];

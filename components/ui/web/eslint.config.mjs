import { defineConfig, globalIgnores } from 'eslint/config';
import graphqlPlugin from '@graphql-eslint/eslint-plugin';
import nextCore from 'eslint-config-next';
import nextTypescript from 'eslint-config-next/typescript';
import stylistic from '@stylistic/eslint-plugin';
import eslintComments from '@eslint-community/eslint-plugin-eslint-comments/configs';
import jsxA11y from 'eslint-plugin-jsx-a11y';
import promise from 'eslint-plugin-promise';
import unicorn from 'eslint-plugin-unicorn';

// The graphql-eslint processor produces virtual .graphql files; keep the JS/TS
// configs from being applied to them.
const codeFiles = ['**/*.{js,jsx,mjs,ts,tsx}'];
const scoped = (configs) => [configs].flat().map((config) => ({ files: codeFiles, ...config }));

export default defineConfig([
  // React, React Hooks, Next.js and TypeScript rules (typescript-eslint recommended).
  ...nextCore,
  ...nextTypescript,
  // eslint-config-next already registers the jsx-a11y plugin; only add the recommended rules.
  ...scoped({ rules: jsxA11y.flatConfigs.recommended.rules }),
  ...scoped(promise.configs['flat/recommended']),
  ...scoped(unicorn.configs.recommended),
  ...scoped(eslintComments.recommended),

  // Validate the gql`` queries in src/graphql against the GraphQL service's schema,
  // so a query that drifts from the schema fails lint.
  {
    files: ['src/graphql/**/*.ts'],
    processor: graphqlPlugin.processor
  },
  {
    files: ['**/*.graphql'],
    plugins: { '@graphql-eslint': graphqlPlugin },
    languageOptions: {
      parser: graphqlPlugin.parser,
      parserOptions: {
        graphQLConfig: {
          schema: '../graphql/src/generated/schema.graphql',
          // Some rules (for example require-selections) also need the full set of operations.
          documents: 'src/graphql/**/*.ts'
        }
      }
    },
    rules: {
      ...graphqlPlugin.configs['flat/operations-recommended'].rules,
      // Existing operations use a Get prefix (GetDomains, ...).
      '@graphql-eslint/naming-convention': 'off',
      // Asks every selection to include `id` for Apollo cache normalization. Useful, but it
      // changes the queries and responses, so it is left as a follow-up.
      '@graphql-eslint/require-selections': 'off'
    }
  },

  globalIgnores([
    '.next*/**',
    'node_modules/**',
    'test-results/**',
    'tmp/**',
    'next-env.d.ts',
    // Hand-synced copy of the GraphQL service typings.
    'src/graphql/typings.ts',
    // Config and build scripts.
    '**/*.js',
    '**/*.mjs'
  ]),

  {
    files: codeFiles,
    plugins: { '@stylistic': stylistic },
    rules: {
      // Formatting. These are the rules the old .eslintrc.json set by hand;
      // @stylistic is where ESLint moved its formatting rules.
      '@stylistic/indent': [2, 2, { SwitchCase: 1 }],
      '@stylistic/quotes': ['warn', 'single', { allowTemplateLiterals: 'always' }],
      '@stylistic/jsx-quotes': ['error', 'prefer-double'],
      '@stylistic/quote-props': ['warn', 'as-needed'],
      '@stylistic/semi': ['warn', 'always'],
      '@stylistic/generator-star-spacing': ['warn', { before: false, after: true }],
      '@stylistic/keyword-spacing': ['warn', { before: true, after: true }],
      '@stylistic/brace-style': ['warn', 'stroustrup'],
      '@stylistic/array-bracket-spacing': ['warn', 'never'],
      '@stylistic/object-curly-spacing': ['warn', 'always'],
      '@stylistic/object-curly-newline': ['warn', {
        ObjectExpression: { multiline: true },
        ObjectPattern: { multiline: true },
        ImportDeclaration: { multiline: true },
        ExportDeclaration: { multiline: true },
        // The old core rule never looked at types; keep type literals and interfaces permissive.
        TSTypeLiteral: { consistent: true },
        TSInterfaceBody: { consistent: true },
        TSEnumBody: { consistent: true }
      }],
      '@stylistic/space-in-parens': ['warn', 'never'],
      '@stylistic/lines-between-class-members': ['warn', 'always', { exceptAfterSingleLine: true }],
      '@stylistic/comma-dangle': ['warn', 'never'],

      strict: ['warn'],
      curly: ['warn', 'all'],
      'no-empty': ['warn', { allowEmptyCatch: true }],
      'new-cap': ['warn', {
        capIsNewExceptions: ['Attachment'],
        newIsCapExceptions: ['model']
      }],
      'no-restricted-syntax': ['error', 'DebuggerStatement', 'LabeledStatement', 'WithStatement'],
      'no-prototype-builtins': 'off',

      '@typescript-eslint/no-use-before-define': ['error', {
        functions: false,
        classes: true,
        variables: true,
        typedefs: true
      }],
      '@typescript-eslint/no-explicit-any': 'off',
      '@typescript-eslint/no-non-null-assertion': 'off',
      '@typescript-eslint/explicit-function-return-type': 'off',
      '@typescript-eslint/explicit-module-boundary-types': 'off',

      'react/react-in-jsx-scope': 'off',
      'react/prop-types': 'off',
      'react/no-unescaped-entities': 'off',

      'unicorn/prevent-abbreviations': 'off',
      'unicorn/filename-case': 'off',
      'unicorn/no-null': 'off',
      'unicorn/explicit-length-check': 'off',
      'unicorn/no-reduce': 'off',
      'unicorn/no-array-reduce': 'off',
      'unicorn/no-useless-undefined': 'off',
      'unicorn/no-abusive-eslint-disable': 'off',

      // New checks (not enforced by the old config) that flag existing code and need
      // case-by-case fixes with behavior review. Tracked as a follow-up; see the PR.
      'react-hooks/exhaustive-deps': 'off',
      'react-hooks/set-state-in-effect': 'off',
      'react-hooks/set-state-in-render': 'off',
      'react-hooks/purity': 'off',
      // `window` and `globalThis` differ for SSR checks like `typeof window`.
      'unicorn/prefer-global-this': 'off',

      'promise/always-return': 'off',
      '@eslint-community/eslint-comments/no-unlimited-disable': 'off',
      '@eslint-community/eslint-comments/disable-enable-pair': ['error', { allowWholeFile: true }]
    }
  }
]);

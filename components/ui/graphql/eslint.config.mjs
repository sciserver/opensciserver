import { defineConfig, globalIgnores } from 'eslint/config';
import js from '@eslint/js';
import tseslint from 'typescript-eslint';
import globals from 'globals';
import stylistic from '@stylistic/eslint-plugin';
import eslintComments from '@eslint-community/eslint-plugin-eslint-comments/configs';
import importPlugin from 'eslint-plugin-import';
import nodePlugin from 'eslint-plugin-n';
import promise from 'eslint-plugin-promise';
import unicorn from 'eslint-plugin-unicorn';

export default defineConfig([
  js.configs.recommended,
  tseslint.configs.recommended,
  promise.configs['flat/recommended'],
  unicorn.configs.recommended,
  eslintComments.recommended,
  // Registers the import plugin with the TypeScript parser and extension settings.
  importPlugin.flatConfigs.typescript,

  globalIgnores([
    'dist/**',
    'node_modules/**',
    // Output of `yarn generate`.
    'src/generated/**',
    // Webpack and other build scripts.
    '**/*.js',
    '**/*.mjs'
  ]),

  {
    languageOptions: { globals: globals.node },
    plugins: { '@stylistic': stylistic, n: nodePlugin },
    settings: {
      'import/resolver': {
        typescript: true,
        node: true
      }
    },
    rules: {
      // Formatting. These are the rules the old .eslintrc.json set by hand;
      // @stylistic is where ESLint moved its formatting rules.
      '@stylistic/indent': [2, 2, { SwitchCase: 1 }],
      '@stylistic/quotes': ['warn', 'single', { allowTemplateLiterals: 'always' }],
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
      'no-console': 'warn',
      'new-cap': ['warn', {
        capIsNewExceptions: ['Attachment'],
        newIsCapExceptions: ['model']
      }],
      'no-restricted-syntax': ['error', 'DebuggerStatement', 'LabeledStatement', 'WithStatement'],
      'no-prototype-builtins': 'off',
      // Replaces import/no-default-export; the only default exports are build configs.
      'no-restricted-exports': ['error', {
        restrictDefaultExports: {
          direct: true,
          named: true,
          defaultFrom: true,
          namedFrom: true,
          namespaceFrom: true
        }
      }],

      // Node.js mistakes. Only the rules that do not depend on an `engines` field or
      // on resolving .ts files; the full recommended set does.
      'n/no-deprecated-api': 'error',
      'n/no-process-exit': 'error',
      'n/handle-callback-err': 'error',
      'n/no-path-concat': 'error',
      'n/no-new-require': 'error',

      'import/no-cycle': 'error',
      'import/no-extraneous-dependencies': 'error',

      '@typescript-eslint/no-use-before-define': ['error', {
        functions: false,
        classes: true,
        variables: true,
        typedefs: true
      }],
      '@typescript-eslint/no-explicit-any': 'off',
      '@typescript-eslint/no-non-null-assertion': 'off',

      'unicorn/prevent-abbreviations': 'off',
      'unicorn/filename-case': 'off',
      'unicorn/no-null': 'off',
      'unicorn/explicit-length-check': 'off',
      'unicorn/no-reduce': 'off',
      'unicorn/no-array-reduce': 'off',
      'unicorn/no-useless-undefined': 'off',
      // The SDL in gql`` templates is deliberately left-aligned.
      'unicorn/template-indent': 'off',
      // The build is CommonJS (ts-loader, module: commonjs), so top-level await is not available.
      'unicorn/prefer-top-level-await': 'off',
      'unicorn/no-abusive-eslint-disable': 'off',

      'promise/always-return': 'off',
      '@eslint-community/eslint-comments/no-unlimited-disable': 'off',
      '@eslint-community/eslint-comments/disable-enable-pair': ['error', { allowWholeFile: true }]
    }
  }
]);

import './styles.css';
import { lang, t } from './i18n';

document.documentElement.lang = lang;
document.title = t.product;
const root = document.getElementById('app')!;

// Split at build time: the demo carries the recordings and no live code, the application the other way round.
if (__DEMO__) {
  void import('./demo').then(({ demo }) => {
    demo(root);
    document.documentElement.dataset['ready'] = 'true';
  });
} else {
  void import('./live').then(async ({ live }) => {
    await live(root);
    document.documentElement.dataset['ready'] = 'true';
  });
}

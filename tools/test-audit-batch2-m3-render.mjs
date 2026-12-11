import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import test from "node:test";
import vm from "node:vm";

function viewer() {
  const writes = [];
  const classes = {toggle() {}, add() {}, remove() {}};
  const stage = {
    classList: classes,
    set innerHTML(html) { writes.push(html); },
    get innerHTML() { return writes.at(-1); },
  };
  const document = {
    getElementById: () => stage,
    documentElement: {classList: classes},
    body: {classList: classes},
  };
  const window = {addEventListener() {}};
  const context = vm.createContext({window, document});
  for (const name of ["mermaid", "latex", "renderer"]) {
    const file = new URL(`../runtime/artifact-${name}.js`, import.meta.url);
    vm.runInContext(readFileSync(file, "utf8"), context);
  }
  return {window, stage, writes};
}

function diagram(count, arrow = "-->") {
  const side = prefix => Array.from({length: count}, (_, i) => prefix + i).join(" & ");
  return `flowchart TD\n${side("L")} ${arrow} ${side("R")}`;
}

test("flowchart construction checks individual and cumulative budgets", () => {
  const {SolbraidMermaid: engine} = viewer().window;
  assert.match(engine.render(diagram(20)), /<svg/);
  for (const arrow of ["-->", "-- label -->"]) {
    assert.throws(() => engine.render(diagram(21, arrow)), /边数超出预算/);
  }
  assert.throws(() => engine.render(diagram(20) + "\nL0 --> R0"), /边数超出预算/);
  const nodes = Array.from({length: 201}, (_, i) => `N${i}[Label]`).join("\n");
  assert.throws(() => engine.render("flowchart TD\n" + nodes), /节点超出预算/);
});

test("math and document entry points return escaped source when a budget is exhausted", () => {
  const engine = viewer().window.SolbraidLatex;
  for (const render of Object.values(engine)) {
    for (const formula of ["{".repeat(40) + "<x>" + "}".repeat(40), "a".repeat(9000) + "<x>", " ".repeat(33000) + "<x>"]) {
      const result = render(formula);
      assert.match(result, /超出渲染预算/);
      assert.ok(result.includes(formula.replace("<x>", "&lt;x&gt;")));
      assert.ok(!result.includes("<x>"));
    }
    assert.match(render("\\frac{1}{2}"), /m-frac/);
  }
});

test("renderer removes previous canvas before reporting current failure", () => {
  const {window, writes, stage} = viewer();
  window.SolbraidStudio.render({kind: "code", content: "previous canvas"});
  assert.match(stage.innerHTML, /previous canvas/);
  window.SolbraidStudio.render({kind: "mermaid", content: diagram(21)});
  assert.equal(writes.at(-2), "");
  assert.match(stage.innerHTML, /mermaid 渲染失败.*边数超出预算/);
  window.SolbraidStudio.render({kind: "code", content: "next canvas"});
  assert.match(stage.innerHTML, /next canvas/);
});

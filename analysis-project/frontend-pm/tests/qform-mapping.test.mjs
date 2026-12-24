// node --experimental-strip-types --test tests/qform-mapping.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import { buildScriptParams, detectBindings, featureChoices, timeChoices, rangeOptions, TIME_TYPES, validTimeRange } from '../src/qform/mapping.ts';

const mapping = {
  topN:'topN', deptName:'deptName', yearPlan:'YearPlan', dimension:'dimension',
  halfYearPlan:'YearPlan', appName:'appName', groupName:'groupName', minCount:'minCount',
  timeRange:'timeRange', perName:'perNo', versionPlan:'versionPlan', productLine:'productLine',
  quarterPlan:'vestQuarter', defectLevel:'defectLevel',
};
const schema = Object.keys(mapping).map(name => ({
  name, type: ['topN', 'minCount', 'perName'].includes(name) ? 'string' : 'array',
}));
const script = {scriptId:'quality', ...detectBindings(schema, mapping), capabilities:{drillToPerson:true}};
const selection = {
  statDim:['杭州开发一部'], drillDim:'统计组', drillValues:['一组'], personValues:[],
  timeType:'按季度', timeValue:'2026年4季度', featureVals:{},
};
const build = (patch = {}, s = script) => buildScriptParams(s, {...selection, ...patch}, [], {});
test('时间类型仅用于切换目标参数，五种范围互斥', () => {
  assert.deepEqual(build(), {
    deptName:['杭州开发一部'], dimension:['统计组'], groupName:['一组'],
    quarterPlan:['2026年4季度'],
  });
  assert.ok(!('timeType' in script.slotMapping));
  assert.deepEqual(timeChoices([script]), TIME_TYPES);
  for (const [timeType,param,timeValue] of [
    ['按日期','timeRange','THIS_WEEK'],['按季度','quarterPlan','2026年4季度'],
    ['按版本','versionPlan','2026年10月份版本'],['按半年','halfYearPlan','2026年上半年'],['按年度','yearPlan','2026年度'],
  ]) {
    const result = build({timeType,timeValue});
    assert.deepEqual(result[param],[timeValue]);
    assert.deepEqual(Object.values(script.slotMapping.timeValue).filter(k => k in result), [param]);
  }
});
test('仅有日期的脚本使用时间字典，禁用其他周期', () => {
  const date = {scriptId:'date',...detectBindings([{name:'as_of',type:'string'}],{as_of:'timeRange'})};
  assert.deepEqual(timeChoices([date,script]),['按日期']);
  assert.deepEqual(rangeOptions('按日期',{'按日期':[]},{timeRange:['TODAY','LAST_WEEK']}),['TODAY','LAST_WEEK']);
  assert.deepEqual(build({timeType:'按日期',timeValue:'TODAY'},date),{as_of:'TODAY'});
});
test('兼容旧周期映射，同时选中不同协议脚本取交集', () => {
  const old = {scriptId:'old',slotMapping:{timeType:{按年度:'annual'},timeValue:'asOf'}};
  assert.deepEqual(timeChoices([script,old]),['按年度','按日期']);
  assert.deepEqual(build({timeType:'按年度',timeValue:'2026年'},old),{annual:'2026年'});
  assert.deepEqual(build({timeType:'按日期',timeValue:'TODAY'},old),{asOf:'TODAY'});
  for (const axis of ['按年度','按日期']) {
    assert.equal(Object.keys(build({timeType:axis},old)).length,1);
  }
});
test('两套下钻枚举、范围字段和不下钻', () => {
  const other = {...script, ...detectBindings(schema,{...mapping, dimension:'drillDown'})};
  for (const [drillDim,dim,alternate,range] of [
    ['统计组','统计组','组维度','groupName'], ['按人','人员','个人维度','perName'],
    ['应用','应用','应用维度','appName'],['产品线','产品线','产品线维度','productLine'],
    ['不下钻','部门','杭研维度',null],
  ]) {
    const result = build({drillDim});
    assert.deepEqual(result.dimension,[dim]);
    assert.deepEqual(build({drillDim},other).dimension,[alternate]);
    if (range) assert.ok(range in result);
    else assert.ok(!('groupName' in result));
  }
});
test('统计组维度独立于组名筛选，清空后省略范围参数', () => {
  for (const [name, value] of [['dimension','统计组'], ['drillDown','组维度']]) {
    const metric = { scriptId:name, ...detectBindings([
      {name,type:'array'}, {name:'groupName',type:'array'},
    ], {}) };
    assert.deepEqual(build({drillValues:[]},metric),{[name]:[value]});
    for (const groups of [['一组'],['一组','二组']]) {
      assert.deepEqual(build({drillValues:groups},metric),{[name]:[value],groupName:groups});
    }
  }
});
test('组内选人保留统计组维度，组名和认证号独立发送', () => {
  const result = build({personValues:['001','002']});
  assert.deepEqual(result.groupName,['一组']);
  assert.deepEqual(result.dimension,['统计组']);
  assert.equal(result.perName,'001,002');
});
test('特色参数按绑定维度取枚举，仅发送到匹配的脚本', () => {
  const dict = {defectLevel:['一类缺陷（瓶颈）'],timeRange:['TODAY']};
  const features = featureChoices([{param:'defectLevel',appliesTo:['quality']},{param:'topN'}],[script],dict);
  assert.deepEqual(features[0].options,dict.defectLevel);
  assert.equal(features[0].control,'多选下拉');
  const input = {...selection,featureVals:{defectLevel:dict.defectLevel,topN:'3'}};
  const result = buildScriptParams(script,input,features,dict);
  assert.deepEqual(result.defectLevel,dict.defectLevel);
  assert.equal(result.topN,'3');
  assert.ok(!('defectLevel' in buildScriptParams({...script,scriptId:'other'},input,features,dict)));
});
test('旧脚本继续接受通用字段，多指标只提供共有周期', () => {
  const legacy = {scriptId:'old',slotMapping:{timeType:'time_type',timeValue:'time_value'}};
  assert.deepEqual(build({},legacy),{time_type:'按季度',time_value:'2026年4季度'});
  const partial = {slotMapping:{timeType:{按季度:'quarterPlan'}}};
  assert.deepEqual(timeChoices([legacy,script,partial]),['按季度']);
});

test('本地缺少特色字典时显示脚本候选项，有字典时以字典为准', () => {
  const features = [{param:'defectLevel', options:['模拟级别']}];
  assert.deepEqual(featureChoices(features,[script],{})[0].options,['模拟级别']);
  assert.deepEqual(featureChoices(features,[script],{defectLevel:['正式级别']})[0].options,['正式级别']);
});

test('按日期支持快捷值和日历，切换时不接受另一种模式的残留值', () => {
  const opts = ['THIS_WEEK', 'TODAY'];
  assert.ok(validTimeRange('按日期', 'TODAY', opts, false));
  assert.ok(validTimeRange('按日期', '2024-02-29', [], true));
  for (const value of ['', '2026-02-29', '2026-13-02', 'TODAY']) {
    assert.equal(validTimeRange('按日期', value, opts, true), false);
  }
  assert.equal(validTimeRange('按日期', '2026-12-01', opts, false), false);
  assert.equal(validTimeRange('按季度', '2026-12-01', opts, true), false);
  for (const value of ['2026-12-01', 'THIS_WEEK']) {
    const result = build({timeType:'按日期', timeValue:value});
    assert.deepEqual(result.timeRange,[value]);
    assert.ok(!('quarterPlan' in result));
  }
});

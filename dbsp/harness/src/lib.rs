// Automatically-generated file
#![allow(dead_code)]
#![allow(non_snake_case)]
#![allow(non_camel_case_types)]
#![allow(unused_imports)]
#![allow(unused_parens)]
#![allow(unused_variables)]
#![allow(unused_mut)]
#![allow(unconditional_panic)]
#![allow(non_upper_case_globals)]
use dbsp::{
    algebra::{ZSet, MulByRef, F32, F64, Semigroup, SemigroupValue, ZRingValue,
         UnimplementedSemigroup, DefaultSemigroup, HasOne, HasZero, AddByRef, NegByRef,
         AddAssignByRef,
    },
    circuit::{
        checkpointer::Checkpoint,
        circuit_builder::CircuitBase,
        Circuit, CircuitConfig,
        NestedCircuit,
        RegionName,
        RootCircuit,
        Stream,
        StepSize
    },
    operator::{
        apply_n,
        dynamic::aggregate::{ArgMinSome, Max, Min, MinSome1, Postprocess},
        dynamic::balance::*,
        ConstantGenerator,
        IncrementalConstantGenerator,
        Generator,
        Fold,
        group::WithCustomOrd,
        time_series::{RelRange, RelOffset, OrdPartitionedIndexedZSet, OrdPartitionedOverStream},
        MaxSemigroup,
        MinSemigroup,
        CmpFunc,
    },
    define_inner_star_join, define_inner_star_join_index, define_inner_star_join_flatmap,
    OrdIndexedZSet, OrdZSet,
    TypedBox,
    utils::*,
    zset,
    indexed_zset,
    DBWeight,
    ZWeight,
    DBData,
    DBSPHandle,
    Error,
    Runtime,
    NumEntries,
    MapHandle, LazyMapHandle, ZSetHandle, OutputHandle,
    dynamic::{DynData,DynDataTyped},
    typed_batch::SpineSnapshot,
};
use feldera_types::{
    program_schema::SqlIdentifier,
    deserialize_table_record, serialize_table_record,
};
use size_of::*;
use ::serde::{Deserialize,Serialize};
use std::{
    collections::BTreeMap,
    convert::identity,
    ops::Neg,
    fmt::{Debug, Formatter, Result as FmtResult},
    path::Path,
    marker::PhantomData,
    sync::Arc,
};
use core::cmp::Ordering;
use feldera_sqllib::*;
use std::sync::OnceLock;
use arcstr::ArcStr;
use std::cell::LazyCell;


use feldera_macros::declare_tuple;
#[cfg(not(target_env = "msvc"))]
#[global_allocator]
static ALLOC: tikv_jemallocator::Jemalloc = tikv_jemallocator::Jemalloc;
#[allow(non_upper_case_globals)]
pub mod stubs;
pub mod udf;
pub use crate::udf::*;
pub fn circuit(cconf: CircuitConfig) -> Result<(DBSPHandle, (
    ZSetHandle<Tup3<i64, i64, i64>>,
    ZSetHandle<Tup8<i64, i32, i32, Option<F64>, Option<SqlString>, i32, Option<SqlString>, SqlString>>,
    OutputHandle<SpineSnapshot<WSet<Tup4<i64, i64, i32, i64>>>>,
    OutputHandle<SpineSnapshot<WSet<Tup3<SqlString, SqlString, SqlString>>>>,
)), Error> {
    let (mut circuit, streams) = Runtime::init_circuit(cconf, |circuit| {
        static STATIC_2730539586b439fd: StaticLazy<Tup0> = StaticLazy::new();
        STATIC_2730539586b439fd.init(move || Tup0::new());
        static STATIC_170253b20e7be62b: StaticLazy<Option<Tup0>> = StaticLazy::new();
        STATIC_170253b20e7be62b.init(move || Some(Tup0::new()));


        let hash = Some("6f390f44ef97e5452f06a293d17ecb6497cc1f25519b0ebd5f43e35935ccb0b5");
        let (s0, handle_s0) = circuit.add_input_zset::<Tup3<i64, i64, i64>>();
        s0.set_persistent_id(hash);
        let hash = Some("b43a09f45fe3a4cfc171c0747c29bc0380294c80a78a4b05fe4471d61c4d11b6");
        let (s1, handle_s1) = circuit.add_input_zset::<Tup8<i64, i32, i32, Option<F64>, Option<SqlString>, i32, Option<SqlString>, SqlString>>();
        s1.set_persistent_id(hash);
        let hash = Some("12e6eb3ee00712f3f6d414c2baf4013e58e5195ac0f7245647095a40944aa2c1");
        let s2: Stream<RootCircuit, WSet<Tup2<i64, i64>>> = circuit.add_source(
            IncrementalConstantGenerator::new(zset!(
                Tup2::new(0i64, 0i64) => 1i64,
                Tup2::new(2i64, 2i64) => 1i64,
            )));
        s2.set_persistent_id(hash);
        let hash = Some("ec0b70afaaf9369fcdc8145f347b648b9c44fc74ff48c5b20ca5343bbf336f5c");
        let s3: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s0.flat_map_index(
            move |p0: &Tup3<i64, i64, i64>, | -> 
            Option<(Tup1<i64>, Tup1<i64>, )> {
                (if (!eq__(
                    (*p0).1,
                    1i64)) {
                    return None::<(Tup1<i64>, Tup1<i64>, )>
                });
                let p1: (Tup1<i64>, Tup1<i64>, ) = (
                    Tup1::new((*p0).2), 
                    Tup1::new((*p0).0), 
                );
                Some(p1)
            }
        );
        s3.set_persistent_id(hash);
        let (s11, ) = circuit.recursive(|circuit, (s5, ): (Stream<NestedCircuit, WSet<Tup2<i64, i64>>>, )| {
            let hash = Some("c907949094f484a0c956ad980f3c0da5d5048b1fc1060d85931b3429a36c3e82");

            s5.set_persistent_id(hash);
            let hash = Some("fe75aa29e72b5b4c2897545a538c39b8ac3757f2cd5233e73240e04f6c23aeef");
            let s6: Stream<NestedCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s5.map_index(
                move |p0: &Tup2<i64, i64>, | -> 
                (Tup1<i64>, Tup1<i64>, ) {
                    (
                        Tup1::new((*p0).0), 
                        Tup1::new((*p0).1), 
                    )
                }
            );
            s6.set_persistent_id(hash);
            let hash = Some("dd4aa7b8985ecddca46f867dfb57d59b5fb7f690cbb1c427c299747f541c0a70");
            let s7 = s3.delta0(circuit);
            s7.set_persistent_id(hash);
            let hash = Some("2d49cc36427e9659ced281a0b98e6369c4f94c30b79cff500783eba61b6b58e9");
            let s8: Stream<NestedCircuit, WSet<Tup2<i64, i64>>> = s7.join(&s6, move |p0: &Tup1<i64>, p1: &Tup1<i64>, p2: &Tup1<i64>, | -> 
            Tup2<i64, i64> {
                Tup2::new((*p1).0, (*p2).0)
            });
            s8.set_persistent_id(hash);

            let hash = Some("5e7c8db12eaeb4a4eb27071bf33dd9cdb73e4c95a108b1f3e1f33a8540da81d8");
            let s9 = s2.delta0(circuit);
            s9.set_persistent_id(hash);
            let hash = Some("992519614461c7909a245c0d70af5451db5d570266bf162a1c634602ef990385");
            let s10: Stream<NestedCircuit, WSet<Tup2<i64, i64>>> = s9.sum([&s8]);
            s10.set_persistent_id(hash);
            let hash = Some("c91b2f36d3af2861ae3698cf2d608c617f5c62a4a22171bbee5bfc7f959b3b49");
            let s11: Stream<NestedCircuit, WSet<Tup2<i64, i64>>> = s10.distinct().mark_distinct();
            s11.set_persistent_id(hash);
            Ok((s11, ))
        }).unwrap();
        let hash = Some(concat!("c91b2f36d3af2861ae3698cf2d608c617f5c62a4a22171bbee5bfc7f959b3b49", ".export"));

        s11.set_persistent_id(hash);
        let hash = Some("c4d2aea70f4fcb6d60e68e17f64440b1880f70ba78122444a2589396ad6bd7e2");
        let s12: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s0.flat_map_index(
            move |p0: &Tup3<i64, i64, i64>, | -> 
            Option<(Tup1<i64>, Tup1<i64>, )> {
                (if (!eq__(
                    (*p0).1,
                    1367i64)) {
                    return None::<(Tup1<i64>, Tup1<i64>, )>
                });
                let p1: (Tup1<i64>, Tup1<i64>, ) = (
                    Tup1::new((*p0).2), 
                    Tup1::new((*p0).0), 
                );
                Some(p1)
            }
        );
        s12.set_persistent_id(hash);
        let hash = Some("0cb023b134afb90d6b902bd8b8e51cb1caae4bc7a5e1b15ac1581e1a57b066a5");
        let s13: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s11.map_index(
            move |p0: &Tup2<i64, i64>, | -> 
            (Tup1<i64>, Tup1<i64>, ) {
                (
                    Tup1::new((*p0).0), 
                    Tup1::new((*p0).1), 
                )
            }
        ).mark_distinct();
        s13.set_persistent_id(hash);
        let hash = Some("bd4cdcb965203db2692379b695e86dd40d66240e76f58da665f0641227ebdac9");
        let s14: Stream<RootCircuit, WSet<Tup2<i64, i64>>> = s12.join_balanced(&s13, move |p0: &Tup1<i64>, p1: &Tup1<i64>, p2: &Tup1<i64>, | -> 
        Tup2<i64, i64> {
            Tup2::new((*p1).0, (*p2).0)
        });
        s14.set_persistent_id(hash);

        let hash = Some("44c0f10118b567d9c39b8a6814c1dda3019836ae18d06ec6f4c318cec1547047");
        let s15: Stream<RootCircuit, WSet<Tup2<i64, i64>>> = s14.filter(
            move |p0: &Tup2<i64, i64>, | -> 
            bool {
                eq__(
                    (*p0).1,
                    0i64)
            }
        );
        s15.set_persistent_id(hash);
        let hash = Some("83e80547e8f1735ea30d0352afc006ef66f09eb32310a7e1f59fb6b4f954c402");
        let s16: Stream<RootCircuit, WSet<Tup2<i64, i64>>> = s15.distinct().mark_distinct();
        s16.set_persistent_id(hash);
        let hash = Some("c51f19edc476ce831f44dc99ed897eb1163893f3058369e22b5ffe58db4a9322");
        let s17: Stream<RootCircuit, WSet<Tup1<i64>>> = s14.flat_map(
            move |p0: &Tup2<i64, i64>, | -> 
            Option<Tup1<i64>> {
                (if (!eq__(
                    (*p0).1,
                    2i64)) {
                    return None::<Tup1<i64>>
                });
                let p1: Tup1<i64> = Tup1::new((*p0).0);
                Some(p1)
            }
        );
        s17.set_persistent_id(hash);
        let hash = Some("8de5e31e12d45b024f2c5f46e3a9c473c18f79c4455797bd8828d3de208a2167");
        let s18: Stream<RootCircuit, WSet<Tup1<i64>>> = s17.distinct().mark_distinct();
        s18.set_persistent_id(hash);
        let hash = Some("1051dffccfef753e54e9553276323582d3cd161d45efe0f01bbbf84280e9e03f");
        let s19: Stream<RootCircuit, WSet<Tup1<i64>>> = s18.distinct().mark_distinct();
        s19.set_persistent_id(hash);
        let hash = Some("11d5d64d07cad13b5c7774b5dfe186856a713cfaf5ac3a9085aebc5cb55e86c7");
        let s20: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup0>> = s19.map_index(
            move |p0: &Tup1<i64>, | -> 
            (Tup1<i64>, Tup0, ) {
                (
                    Tup1::new((*p0).0), 
                    STATIC_2730539586b439fd.clone(), 
                )
            }
        ).mark_distinct();
        s20.set_persistent_id(hash);
        let hash = Some("a78565119d745bf00ec68865bf1f7d3bb71c9c72dd11f25d93e2542490180274");
        let s21: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s0.flat_map_index(
            move |p0: &Tup3<i64, i64, i64>, | -> 
            Option<(Tup1<i64>, Tup1<i64>, )> {
                (if (!eq__(
                    (*p0).1,
                    1368i64)) {
                    return None::<(Tup1<i64>, Tup1<i64>, )>
                });
                let p1: (Tup1<i64>, Tup1<i64>, ) = (
                    Tup1::new((*p0).0), 
                    Tup1::new((*p0).2), 
                );
                Some(p1)
            }
        );
        s21.set_persistent_id(hash);
        let hash = Some("6e46fbb905bbf7237b130bae6413b33781cc039d7c02005e3638f7bf20e5b4ea");
        let s22: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s20.join_index_balanced(&s21, 
        move |p0: &Tup1<i64>, p1: &Tup0, p2: &Tup1<i64>, | -> 
        Option<(Tup1<i64>, Tup1<i64>, )> {
            Some((
                Tup1::new((*p2).0), 
                Tup1::new((*p0).0), 
            ))
        });
        s22.set_persistent_id(hash);

        let hash = Some("2f32b20e67d3caf7e2c4cc258b7d406dc7c6ded2b80c11edce5dc58b1a0e7d2a");
        let s23: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Option<Tup0>>> = s16.map_index(
            move |p0: &Tup2<i64, i64>, | -> 
            (Tup1<i64>, Option<Tup0>, ) {
                (
                    Tup1::new((*p0).0), 
                    STATIC_170253b20e7be62b.clone(), 
                )
            }
        );
        s23.set_persistent_id(hash);
        let hash = Some("a0529b9aca26d4949ef891140ce77df72a9e7759c68e6c7a9b54b31fc32a21cf");
        let s24: Stream<RootCircuit, WSet<Tup3<i64, i64, Option<i64>>>> = s22.left_join_flatmap_balanced(
            &s23, move |p0: &Tup1<i64>, p1: &Tup1<i64>, p2: &Option<Tup0>, | -> 
            Option<Tup3<i64, i64, Option<i64>>> {
                let p3: Tup3<i64, i64, Option<i64>> = Tup3::new(
                    (*p1).0, 
                    (*p0).0, 
                    (if (*p2).is_none() {
                        None::<i64>
                    } else {
                        Some((*p0).0)
                    }));
                (if p3.2.as_ref().cloned().is_none() {
                    Some(p3)
                } else {
                    None::<Tup3<i64, i64, Option<i64>>>
                })
            }
        );
        s24.set_persistent_id(hash);
        let hash = Some("ebeafa071ddd49655489130314dca4b56a144172f56fe5b0c1646c8d4c649943");
        let s25: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup1<i64>>> = s18.map_index(
            move |p0: &Tup1<i64>, | -> 
            (Tup1<i64>, Tup1<i64>, ) {
                (
                    Tup1::new((*p0).0), 
                    Tup1::new((*p0).0), 
                )
            }
        ).mark_distinct();
        s25.set_persistent_id(hash);
        let hash = Some("34c134eca2afb24a5848feb8986d6d174fb089d4b8d25eaabcaf9072b5c417f6");
        let s26: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup0>> = s25.join_index_balanced(&s25, 
        move |p0: &Tup1<i64>, p1: &Tup1<i64>, p2: &Tup1<i64>, | -> 
        Option<(Tup1<i64>, Tup0, )> {
            Some((
                Tup1::new((*p2).0), 
                STATIC_2730539586b439fd.clone(), 
            ))
        });
        s26.set_persistent_id(hash);

        let hash = Some("b857a583a454a79aa0e829f75780ad05183b33927971d9991ea39261b964d477");
        let s27: Stream<RootCircuit, IndexedWSet<Tup1<i64>, Tup3<i64, i32, i64>>> = s24.map_index(
            move |p0: &Tup3<i64, i64, Option<i64>>, | -> 
            (Tup1<i64>, Tup3<i64, i32, i64>, ) {
                (
                    Tup1::new((*p0).0), 
                    Tup3::new(
                        (*p0).1, 
                        0i32, 
                        -1i64), 
                )
            }
        );
        s27.set_persistent_id(hash);
        let hash = Some("c0a096f59261e211090a0f2ee6b3c46db7bbb934eb6748256e85447e867affe5");
        let s28: Stream<RootCircuit, WSet<Tup4<i64, i64, i32, i64>>> = s26.join_balanced(&s27, move |p0: &Tup1<i64>, p1: &Tup0, p2: &Tup3<i64, i32, i64>, | -> 
        Tup4<i64, i64, i32, i64> {
            Tup4::new(
                (*p0).0, 
                (*p2).0, 
                (*p2).1, 
                (*p2).2)
        });
        s28.set_persistent_id(hash);

        let hash = Some("7260db2ee6c14745b5713fb00966fa2201f34dc1c8e41466423b60c2e09bbd3c");
        let handle_s29 = s28.accumulate_output_persistent(hash);

        let hash = Some("f11bcf8ec65979e96fa2b731905e9ce3c0652db849b907c7887295c8241eb2a6");
        let s30: Stream<RootCircuit, WSet<Tup3<SqlString, SqlString, SqlString>>> = circuit.add_source(
            IncrementalConstantGenerator::new(zset!()));
        s30.set_persistent_id(hash);
        let hash = Some("f096f7da73c7dd23ed44bfd97579a9aec79ee751ee932a9234af3730f01c9b44");
        let handle_s31 = s30.accumulate_output_persistent(hash);

        Ok((handle_s0.clone(), handle_s1.clone(), handle_s29.clone(), handle_s31.clone(), ))
    })?;
    Ok((circuit, streams))
}

